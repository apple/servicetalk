/*
 * Copyright © 2018-2019, 2026 Apple Inc. and the ServiceTalk project authors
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
import io.servicetalk.concurrent.api.TestPublisher;
import io.servicetalk.concurrent.api.TestSubscription;
import io.servicetalk.concurrent.test.internal.TestPublisherSubscriber;
import io.servicetalk.transport.netty.internal.FlushStrategy.FlushSender;
import io.servicetalk.transport.netty.internal.FlushStrategy.WriteEventsListener;
import io.servicetalk.transport.netty.internal.SplittingFlushStrategy.FlushBoundaryProvider.FlushBoundary;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;

import static io.servicetalk.concurrent.api.SourceAdapters.toSource;
import static io.servicetalk.concurrent.internal.DeliberateException.DELIBERATE_EXCEPTION;
import static io.servicetalk.transport.netty.internal.FlushStrategies.flushOnEnd;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class FlushTest extends AbstractFlushTest {

    private final TestPublisher<String> source = new TestPublisher<>();
    private final TestPublisherSubscriber<String> subscriber = new TestPublisherSubscriber<>();
    private FlushSender flushSender;
    private MockFlushStrategy strategy;

    @BeforeEach
    void setUp() {
        strategy = new MockFlushStrategy();
        toSource(super.setup(source, strategy)).subscribe(subscriber);
        flushSender = strategy.verifyApplied();
    }

    @Test
    void testFlushOnEach() {
        writeAndFlush("Hello");

        verifyWriteAndFlushAfter("Hello");
        verifyNoMoreInteractions(channel);
    }

    @Test
    void testBatchFlush() {
        writeAndFlush("Hello1", "Hello2", "Hello3");

        verifyWriteAndFlushAfter("Hello1", "Hello2", "Hello3");
        verifyNoMoreInteractions(channel);
    }

    @Test
    void testMultipleBatchFlush() {
        writeAndFlush("Hello1", "Hello2", "Hello3");

        verifyWriteAndFlushAfter("Hello1", "Hello2", "Hello3");
        verifyNoMoreInteractions(channel);

        writeAndFlush("Hello4", "Hello5");

        verifyWriteAndFlushAfter("Hello4", "Hello5");
        verifyNoMoreInteractions(channel);
    }

    @Test
    void testCancel() {
        final TestSubscription subscription = new TestSubscription();
        source.onSubscribe(subscription);
        subscriber.awaitSubscription().cancel();

        verify(channel).eventLoop();
        verifyNoMoreInteractions(channel);
        assertThat(subscriber.pollOnNext(10, MILLISECONDS), is(nullValue()));
        assertThat(subscriber.pollTerminal(10, MILLISECONDS), is(nullValue()));

        assertTrue(subscription.isCancelled());
        strategy.verifyWriteCancelled();
    }

    @Test
    void testSourceComplete() {
        source.onComplete();
        subscriber.awaitOnComplete();
        strategy.verifyWriteTerminated();
    }

    @Test
    void testSourceEmitError() {
        source.onError(DELIBERATE_EXCEPTION);
        assertThat(subscriber.awaitOnError(), sameInstance(DELIBERATE_EXCEPTION));
        strategy.verifyWriteTerminated();
    }

    private static Publisher<String> reentrantPublisher(final String... items) {
        return new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> subscriber) {
                subscriber.onSubscribe(new Subscription() {
                    private int index;
                    private boolean cancelled;

                    @Override
                    public void request(final long n) {
                        if (cancelled || index >= items.length) {
                            return;
                        }
                        if (n <= 0) {
                            cancelled = true;
                            subscriber.onError(new IllegalArgumentException("Invalid demand: " + n));
                            return;
                        }
                        long remaining = n;
                        while (remaining-- > 0 && !cancelled && index < items.length) {
                            final String item = items[index++];
                            subscriber.onNext(item);
                            if (!cancelled && index == items.length) {
                                cancelled = true;
                                subscriber.onComplete();
                                return;
                            }
                        }
                    }

                    @Override
                    public void cancel() {
                        cancelled = true;
                    }
                });
            }
        };
    }

    @Test
    void reentrantRequestInOnNextPreservesWriteEventsOrder() {
        final List<String> events = new ArrayList<>();
        FlushStrategy recordingStrategy = sender -> new WriteEventsListener() {
            @Override
            public void writeStarted() {
                events.add("started");
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                events.add("item:" + written);
            }

            @Override
            public void writeTerminated() {
                events.add("terminated");
            }

            @Override
            public void writeCancelled() {
                events.add("cancelled");
            }
        };

        Publisher<String> flushed = super.setup(reentrantPublisher("meta", "payload", "trailers"), recordingStrategy);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(1);
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(events, contains("started", "item:meta", "item:payload", "item:trailers", "terminated"));
    }

    @Test
    @SuppressWarnings("deprecation")
    void reentrantRequestInOnNextPreservesSplittingFlushStrategyBoundaries() {
        final List<String> events = new ArrayList<>();
        FlushStrategy delegate = sender -> {
            WriteEventsListener flushOnEndListener = flushOnEnd().apply(sender);
            return new WriteEventsListener() {
                @Override
                public void writeStarted() {
                    events.add("delegate:started");
                    flushOnEndListener.writeStarted();
                }

                @Override
                public void itemWritten(@Nullable final Object written) {
                    events.add("delegate:item:" + written);
                    flushOnEndListener.itemWritten(written);
                }

                @Override
                public void writeTerminated() {
                    events.add("delegate:terminated");
                    flushOnEndListener.writeTerminated();
                }

                @Override
                public void writeCancelled() {
                    events.add("delegate:cancelled");
                    flushOnEndListener.writeCancelled();
                }
            };
        };
        SplittingFlushStrategy splitting = new SplittingFlushStrategy(delegate, item -> {
            if ("meta".equals(item)) {
                return FlushBoundary.Start;
            }
            if ("trailers".equals(item)) {
                return FlushBoundary.End;
            }
            return FlushBoundary.InProgress;
        });

        Publisher<String> flushed = super.setup(reentrantPublisher("meta", "payload", "trailers"), splitting);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(1);
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(events, contains(
                "delegate:started",
                "delegate:item:meta",
                "delegate:item:payload",
                "delegate:item:trailers",
                "delegate:terminated"));
        super.verifyWriteAndFlushAfter("meta", "payload", "trailers");
        verifyNoMoreInteractions(channel);
    }

    @Test
    void reentrantCancelInOnNextDoesNotForwardDeferredRequest() {
        final List<String> events = new ArrayList<>();
        final List<Long> upstreamRequests = new ArrayList<>();
        Publisher<String> custom = new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> s) {
                s.onSubscribe(new Subscription() {
                    private boolean done;

                    @Override
                    public void request(final long n) {
                        upstreamRequests.add(n);
                        if (!done) {
                            done = true;
                            s.onNext("meta");
                        }
                    }

                    @Override
                    public void cancel() {
                        done = true;
                        events.add("upstream:cancelled");
                    }
                });
            }
        };
        FlushStrategy recordingStrategy = sender -> new WriteEventsListener() {
            @Override
            public void writeStarted() {
                events.add("started");
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                events.add("item:" + written);
            }

            @Override
            public void writeTerminated() {
                events.add("terminated");
            }

            @Override
            public void writeCancelled() {
                events.add("cancelled");
            }
        };

        Publisher<String> flushed = super.setup(custom, recordingStrategy);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(1);
                sub.cancel();
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(upstreamRequests, contains(1L));
        assertThat(events, contains("started", "upstream:cancelled", "cancelled", "item:meta"));
    }

    @Test
    void reentrantInvalidRequestInOnNextIsForwardedAfterItemWritten() {
        final List<String> events = new ArrayList<>();
        FlushStrategy recordingStrategy = sender -> new WriteEventsListener() {
            @Override
            public void writeStarted() {
                events.add("started");
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                events.add("item:" + written);
            }

            @Override
            public void writeTerminated() {
                events.add("terminated");
            }

            @Override
            public void writeCancelled() {
                events.add("cancelled");
            }
        };

        final List<Throwable> errors = new ArrayList<>();
        Publisher<String> flushed = super.setup(reentrantPublisher("meta", "trailers"), recordingStrategy);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(0);
            }

            @Override
            public void onError(final Throwable t) {
                errors.add(t);
            }

            @Override
            public void onComplete() {
                throw new AssertionError("Expected onError for invalid demand");
            }
        });

        assertThat(events, contains("started", "item:meta", "terminated"));
        assertThat(errors.size(), is(1));
        assertTrue(errors.get(0) instanceof IllegalArgumentException);
    }

    @Test
    void reentrantOnNextDeepSynchronousChainDoesNotOverflowStack() {
        final int count = 10_000;
        final String[] items = new String[count];
        for (int i = 0; i < count; i++) {
            items[i] = "m" + i;
        }
        final int[] writtenCount = {0};
        final boolean[] terminated = {false};
        FlushStrategy verifyingStrategy = sender -> new WriteEventsListener() {
            @Override
            public void writeStarted() {
                // noop
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                assertThat(written, is("m" + writtenCount[0]));
                writtenCount[0]++;
            }

            @Override
            public void writeTerminated() {
                assertThat(writtenCount[0], is(count));
                terminated[0] = true;
            }

            @Override
            public void writeCancelled() {
                throw new AssertionError("Unexpected cancel");
            }
        };

        Publisher<String> flushed = super.setup(reentrantPublisher(items), verifyingStrategy);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(1);
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(writtenCount[0], is(count));
        assertTrue(terminated[0]);
    }

    @Test
    void concurrentCancelDuringDeferredDrainSerializesUpstreamSubscription() throws Exception {
        final CountDownLatch enteredDeferredRequest = new CountDownLatch(1);
        final CountDownLatch releaseDeferredRequest = new CountDownLatch(1);
        final CountDownLatch cancelObserved = new CountDownLatch(1);
        final AtomicInteger inUpstream = new AtomicInteger();
        final AtomicBoolean overlapDetected = new AtomicBoolean();
        final AtomicReference<Subscriber<? super String>> upstreamSubscriber = new AtomicReference<>();

        Publisher<String> asyncSource = new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> s) {
                upstreamSubscriber.set(s);
                s.onSubscribe(new Subscription() {
                    private int requestCalls;

                    @Override
                    public void request(final long n) {
                        if (inUpstream.incrementAndGet() > 1) {
                            overlapDetected.set(true);
                        }
                        try {
                            if (++requestCalls == 2) {
                                // Second request comes from drainDeferredRequests() after async onNext.
                                enteredDeferredRequest.countDown();
                                try {
                                    releaseDeferredRequest.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        } finally {
                            inUpstream.decrementAndGet();
                        }
                    }

                    @Override
                    public void cancel() {
                        if (inUpstream.incrementAndGet() > 1) {
                            overlapDetected.set(true);
                        }
                        try {
                            cancelObserved.countDown();
                        } finally {
                            inUpstream.decrementAndGet();
                        }
                    }
                });
            }
        };

        final AtomicReference<Subscription> downstreamSub = new AtomicReference<>();
        Publisher<String> flushed = super.setup(asyncSource, flushOnEnd());
        toSource(flushed).subscribe(new Subscriber<String>() {
            @Override
            public void onSubscribe(final Subscription s) {
                downstreamSub.set(s);
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                downstreamSub.get().request(1);
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        // Deliver onNext asynchronously (outside initial request(1) stack) so ConcurrentSubscription lock is idle.
        Thread emitter = new Thread(() -> upstreamSubscriber.get().onNext("meta"));
        emitter.start();
        assertTrue(enteredDeferredRequest.await(5_000, MILLISECONDS));

        // Concurrently cancel from another thread while emitter is inside upstream.request(1).
        Thread canceller = new Thread(() -> downstreamSub.get().cancel());
        canceller.start();
        canceller.join(5_000);
        // Upstream cancel must not run while upstream.request is still active.
        assertFalse(cancelObserved.await(50, MILLISECONDS));
        releaseDeferredRequest.countDown();

        emitter.join(5_000);
        assertTrue(cancelObserved.await(5_000, MILLISECONDS));
        assertFalse(overlapDetected.get(), "Concurrent upstream request() and cancel() detected");
    }

    @Test
    void reentrantRequestFromItemWrittenFlushDefersUntilItemWrittenCompletes() {
        final List<String> events = new ArrayList<>();
        final AtomicReference<Subscription> downstreamSub = new AtomicReference<>();
        FlushStrategy flushTriggersRequest = sender -> new WriteEventsListener() {
            private int count;

            @Override
            public void writeStarted() {
                events.add("started");
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                events.add("item:enter:" + written);
                if (++count == 1) {
                    // Simulate channel.flush() synchronously invoking channelWritable() -> request(1).
                    downstreamSub.get().request(1);
                }
                events.add("item:exit:" + written);
            }

            @Override
            public void writeTerminated() {
                events.add("terminated");
            }

            @Override
            public void writeCancelled() {
                events.add("cancelled");
            }
        };

        Publisher<String> flushed = super.setup(reentrantPublisher("meta", "trailers"), flushTriggersRequest);
        toSource(flushed).subscribe(new Subscriber<String>() {
            @Override
            public void onSubscribe(final Subscription s) {
                downstreamSub.set(s);
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                // demand is driven from itemWritten above
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(events, contains(
                "started",
                "item:enter:meta",
                "item:exit:meta",
                "item:enter:trailers",
                "item:exit:trailers",
                "terminated"));
    }

    @Test
    void reentrantOnErrorDuringDeferredDrainPreservesOrder() {
        final List<String> events = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        Publisher<String> failing = new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> s) {
                s.onSubscribe(new Subscription() {
                    private int calls;

                    @Override
                    public void request(final long n) {
                        if (++calls == 1) {
                            s.onNext("meta");
                        } else {
                            s.onError(DELIBERATE_EXCEPTION);
                        }
                    }

                    @Override
                    public void cancel() {
                        // noop
                    }
                });
            }
        };
        FlushStrategy recording = sender -> new WriteEventsListener() {
            @Override
            public void writeStarted() {
                events.add("started");
            }

            @Override
            public void itemWritten(@Nullable final Object written) {
                events.add("item:" + written);
            }

            @Override
            public void writeTerminated() {
                events.add("terminated");
            }

            @Override
            public void writeCancelled() {
                events.add("cancelled");
            }
        };

        Publisher<String> flushed = super.setup(failing, recording);
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                sub.request(1);
            }

            @Override
            public void onError(final Throwable t) {
                errors.add(t);
            }

            @Override
            public void onComplete() {
                throw new AssertionError("Expected onError");
            }
        });

        assertThat(events, contains("started", "item:meta", "terminated"));
        assertThat(errors, contains(DELIBERATE_EXCEPTION));
    }

    @Test
    void reentrantOverflowAndMixedInvalidRequestsAreHandledCorrectly() {
        final List<Long> upstreamRequests = new ArrayList<>();
        Publisher<String> tracking = new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> s) {
                s.onSubscribe(new Subscription() {
                    private int calls;

                    @Override
                    public void request(final long n) {
                        upstreamRequests.add(n);
                        if (++calls == 1) {
                            s.onNext("overflow");
                        } else if (calls == 2) {
                            s.onNext("validThenInvalid");
                        }
                    }

                    @Override
                    public void cancel() {
                        // noop
                    }
                });
            }
        };

        Publisher<String> flushed = super.setup(tracking, flushOnEnd());
        toSource(flushed).subscribe(new Subscriber<String>() {
            private Subscription sub;

            @Override
            public void onSubscribe(final Subscription s) {
                this.sub = s;
                s.request(1);
            }

            @Override
            public void onNext(@Nullable final String s) {
                if ("overflow".equals(s)) {
                    sub.request(Long.MAX_VALUE);
                    sub.request(1);
                } else if ("validThenInvalid".equals(s)) {
                    sub.request(1);
                    sub.request(-5);
                    sub.request(2);
                }
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                // noop
            }
        });

        assertThat(upstreamRequests, contains(1L, Long.MAX_VALUE, -5L));
    }

    @Test
    void deferredRequestIsDiscardedWhenOnNextThrows() {
        final List<Long> upstreamRequests = new ArrayList<>();
        Publisher<String> tracking = new Publisher<String>() {
            @Override
            protected void handleSubscribe(final Subscriber<? super String> s) {
                s.onSubscribe(new Subscription() {
                    @Override
                    public void request(final long n) {
                        upstreamRequests.add(n);
                        if (upstreamRequests.size() == 1) {
                            s.onNext("meta");
                        }
                    }

                    @Override
                    public void cancel() {
                        // noop
                    }
                });
            }
        };

        Publisher<String> flushed = super.setup(tracking, flushOnEnd());
        final AtomicReference<Subscription> subRef = new AtomicReference<>();
        toSource(flushed).subscribe(new Subscriber<String>() {
            @Override
            public void onSubscribe(final Subscription s) {
                subRef.set(s);
            }

            @Override
            public void onNext(@Nullable final String s) {
                subRef.get().request(1);
                throw DELIBERATE_EXCEPTION;
            }

            @Override
            public void onError(final Throwable t) {
                throw new AssertionError("Unexpected error", t);
            }

            @Override
            public void onComplete() {
                throw new AssertionError("Unexpected complete");
            }
        });

        assertThrows(RuntimeException.class, () -> subRef.get().request(1));
        assertThat(upstreamRequests, contains(1L));
    }

    private void writeAndFlush(String... items) {
        if (items.length == 0) {
            return;
        }
        subscriber.awaitSubscription().request(items.length);
        source.onNext(items);
        flushSender.flush();
    }

    @Override
    void verifyWriteAndFlushAfter(final String... items) {
        super.verifyWriteAndFlushAfter(items);
        assertThat(subscriber.takeOnNext(items.length), contains(items));
        strategy.verifyItemWritten(items.length);
    }
}
