/*
 * Copyright © 2018, 2020, 2026 Apple Inc. and the ServiceTalk project authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.servicetalk.transport.netty.internal;

import io.servicetalk.concurrent.PublisherSource.Subscriber;
import io.servicetalk.concurrent.PublisherSource.Subscription;
import io.servicetalk.concurrent.api.Publisher;
import io.servicetalk.concurrent.internal.ConcurrentSubscription;
import io.servicetalk.transport.api.ConnectionObserver.WriteObserver;
import io.servicetalk.transport.netty.internal.FlushStrategy.WriteEventsListener;

import io.netty.channel.Channel;
import io.netty.util.concurrent.EventExecutor;

import javax.annotation.Nullable;

import static io.servicetalk.concurrent.internal.FlowControlUtils.addWithOverflowProtection;
import static io.servicetalk.concurrent.internal.SubscriberUtils.isRequestNValid;
import static io.servicetalk.utils.internal.ThrowableUtils.addSuppressed;
import static java.util.Objects.requireNonNull;

/**
 * Utilities related to channel flush.
 */
final class Flush {

    private Flush() {
        // no instances
    }

    /**
     * Apply the passed {@link FlushStrategy} to the passed {@link Publisher} such that the passed {@link Channel} is
     * flushed according to the {@link FlushStrategy}.
     *
     * @param channel Channel to flush.
     * @param source Original source.
     * @param flushStrategy {@link FlushStrategy} to apply.
     * @param observer a {@link WriteObserver} to report write events
     * @param <T> Type of elements emitted by {@code source}.
     * @return {@link Publisher} that forwards all items from {@code source} and flushes the channel as directed by
     * {@link FlushStrategy}.
     */
    static <T> Publisher<T> composeFlushes(Channel channel, Publisher<T> source, FlushStrategy flushStrategy,
                                           WriteObserver observer) {
        requireNonNull(channel);
        requireNonNull(flushStrategy);
        return source.liftSync(subscriber -> new FlushSubscriber<>(flushStrategy, subscriber, channel, observer));
    }

    private static final class FlushSubscriber<T> implements Subscriber<T> {
        private final EventExecutor eventLoop;
        private final Subscriber<? super T> subscriber;
        private final WriteObserver observer;
        private final WriteEventsListener writeEventsListener;
        private volatile boolean enqueueFlush;
        @Nullable
        private FlushSubscription flushSubscription;
        // Non-volatile thread confinement marker for same-thread re-entrant Subscription.request(n) inside onNext(t).
        // Under Reactive Streams Rule 1.3 onNext calls are serialized; a thread only writes itself on entry and clears
        // to the prior value (null on outermost exit) in finally. By JLS §17.4.5/§17.4.8, another thread can never
        // observe onNextThread == Thread.currentThread(), so deferred* fields are strictly confined to the active
        // onNext thread without volatile stores on the hot path.
        @Nullable
        private Thread onNextThread;
        private boolean drainingRequests;
        private volatile boolean terminated;
        private long deferredRequestN;
        private boolean hasDeferredInvalidRequest;
        private long deferredInvalidRequestN;

        FlushSubscriber(FlushStrategy flushStrategy, Subscriber<? super T> subscriber, Channel channel,
                        WriteObserver observer) {
            this.eventLoop = requireNonNull(channel.eventLoop());
            this.subscriber = requireNonNull(subscriber);
            this.observer = observer;
            this.writeEventsListener = flushStrategy.apply(() -> {
                observer.onFlushRequest();
                if (enqueueFlush) {
                    eventLoop.execute(channel::flush);
                } else {
                    channel.flush();
                }
            });
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            final FlushSubscription wrapped = new FlushSubscription(subscription);
            this.flushSubscription = wrapped;
            try {
                writeEventsListener.writeStarted();
            } finally {
                // Any exceptions that occur will escape this method and bubble up to the Source. If this occurs the
                // Subscription is considered cancelled and the Source should terminate this Subscriber with an onError.
                // Before the exception propagates we must call onSubscribe so subscriber is ready for onError.
                subscriber.onSubscribe(wrapped);
            }
        }

        @Override
        public void onNext(T t) {
            // We do a volatile load on enqueueFlush because for users on the "slow path" (writing off the event loop
            // thread) we can avoid the volatile store on each onNext operation. Note since we only store to
            // enqueueFlush in this Subscriber method there will be no concurrency so we don't have to use any atomic
            // operations.
            // We check the enqueueFlush after inEventLoop because for users which want the "fast path" (writing on
            // event loop thread) we short circuit on the "in event loop check".
            if (!eventLoop.inEventLoop() && !enqueueFlush) {
                enqueueFlush = true;
            }
            observer.itemReceived(t);
            final Thread prevThread = onNextThread;
            onNextThread = Thread.currentThread();
            try {
                subscriber.onNext(t);
                writeEventsListener.itemWritten(t);
            } catch (Throwable cause) {
                deferredRequestN = 0;
                hasDeferredInvalidRequest = false;
                throw cause;
            } finally {
                onNextThread = prevThread;
            }
            if (prevThread == null) {
                drainDeferredRequests();
            }
        }

        private void deferRequest(final long n) {
            if (isRequestNValid(n)) {
                deferredRequestN = addWithOverflowProtection(deferredRequestN, n);
            } else if (!hasDeferredInvalidRequest) {
                hasDeferredInvalidRequest = true;
                deferredInvalidRequestN = n;
            }
        }

        private void drainDeferredRequests() {
            if (drainingRequests || (deferredRequestN == 0 && !hasDeferredInvalidRequest)) {
                return;
            }
            final FlushSubscription subscription = flushSubscription;
            assert subscription != null;
            drainingRequests = true;
            try {
                while (!terminated && !subscription.isCancelled()) {
                    if (hasDeferredInvalidRequest) {
                        final long invalidN = deferredInvalidRequestN;
                        hasDeferredInvalidRequest = false;
                        deferredRequestN = 0;
                        subscription.requestDeferred(invalidN);
                        return;
                    }
                    final long n = deferredRequestN;
                    if (n == 0) {
                        return;
                    }
                    deferredRequestN = 0;
                    subscription.requestDeferred(n);
                }
            } finally {
                deferredRequestN = 0;
                hasDeferredInvalidRequest = false;
                drainingRequests = false;
            }
        }

        @Override
        public void onError(Throwable t) {
            terminated = true;
            try {
                writeEventsListener.writeTerminated();
            } catch (Throwable t1) {
                addSuppressed(t, t1);
            }
            subscriber.onError(t);
        }

        @Override
        public void onComplete() {
            terminated = true;
            try {
                writeEventsListener.writeTerminated();
            } catch (Throwable t) {
                subscriber.onError(t);
                return;
            }
            subscriber.onComplete();
        }

        private final class FlushSubscription extends ConcurrentSubscription {
            private volatile boolean cancelled;

            FlushSubscription(final Subscription subscription) {
                super(subscription);
            }

            @Override
            public void request(final long n) {
                observer.requestedToWrite(n);
                if (onNextThread == Thread.currentThread()) {
                    deferRequest(n);
                } else {
                    super.request(n);
                }
            }

            void requestDeferred(final long n) {
                super.request(n);
            }

            boolean isCancelled() {
                return cancelled;
            }

            @Override
            public void cancel() {
                cancelled = true;
                observer.writeCancelled();
                super.cancel();
                writeEventsListener.writeCancelled();
            }
        }
    }
}
