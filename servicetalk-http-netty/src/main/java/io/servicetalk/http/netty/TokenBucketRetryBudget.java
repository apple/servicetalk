/*
 * Copyright © 2026 Apple Inc. and the ServiceTalk project authors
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
package io.servicetalk.http.netty;

import io.servicetalk.http.api.HttpRequestMetaData;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.ToIntBiFunction;

import static io.servicetalk.utils.internal.NumberUtils.ensureNonNegative;

final class TokenBucketRetryBudget implements RetryBudget {

    private static final AtomicIntegerFieldUpdater<TokenBucketRetryBudget> tokensUpdater =
            AtomicIntegerFieldUpdater.newUpdater(TokenBucketRetryBudget.class, "tokens");

    private final int capacity;
    private final ToIntBiFunction<HttpRequestMetaData, Throwable> retryCost;
    private volatile int tokens;

    TokenBucketRetryBudget(final int capacity, final ToIntBiFunction<HttpRequestMetaData, Throwable> retryCost) {
        this.capacity = capacity;
        this.retryCost = retryCost;
        this.tokens = capacity;
    }

    @Override
    public RequestBudget newRequest(final HttpRequestMetaData requestMetaData) {
        return new TokenBucketRequestBudget(requestMetaData);
    }

    int tokens() {
        return tokens;
    }

    private boolean tryAcquire(final int amount) {
        for (;;) {
            final int current = tokens;
            if (current < amount) {
                return false;
            }
            if (tokensUpdater.compareAndSet(this, current, current - amount)) {
                return true;
            }
        }
    }

    private void release(final int amount) {
        for (;;) {
            final int current = tokens;
            final int next = (int) Math.min((long) current + amount, capacity);
            if (tokensUpdater.compareAndSet(this, current, next)) {
                return;
            }
        }
    }

    @Override
    public String toString() {
        return TokenBucketRetryBudget.class.getSimpleName() + "{capacity=" + capacity + ", tokens=" + tokens + '}';
    }

    private final class TokenBucketRequestBudget implements RequestBudget {
        private final HttpRequestMetaData requestMetaData;
        private int lastAcquired;

        TokenBucketRequestBudget(final HttpRequestMetaData requestMetaData) {
            this.requestMetaData = requestMetaData;
        }

        @Override
        public boolean tryRetry(final int attempt, final Throwable cause) {
            final int cost = ensureNonNegative(retryCost.applyAsInt(requestMetaData, cause), "retryCost");
            if (!tryAcquire(cost)) {
                return false;
            }
            lastAcquired = cost;
            return true;
        }

        @Override
        public void onSuccess() {
            // A request that was never retried still adds a token, so a bucket drained by retries refills from
            // successful traffic.
            release(Math.max(lastAcquired, 1));
        }

        // A request that fails or is cancelled keeps the tokens its retries took.
        @Override
        public void onFailure(final Throwable cause) {
        }

        @Override
        public void onCancel() {
        }
    }
}
