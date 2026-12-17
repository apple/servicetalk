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
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.Builder;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;

/**
 * A limit on retries across all requests of a {@link RetryingHttpRequesterFilter}, in addition to the per-request
 * limits of {@link BackOffPolicy} and {@link Builder#maxTotalRetries(int)}.
 * <p>
 * Implementations must be thread-safe and must not block. An exception from a budget is logged: from
 * {@link #newRequest(HttpRequestMetaData)} the request runs without a budget, and from
 * {@link RequestBudget#tryRetry(int, Throwable)} the retry is denied.
 *
 * @see Builder#retryBudget(RetryBudget)
 * @see RetryBudgets
 */
@FunctionalInterface
public interface RetryBudget {

    /**
     * Called once per request, when it is subscribed.
     *
     * @param requestMetaData the request.
     * @return the {@link RequestBudget} that tracks this request.
     */
    RequestBudget newRequest(HttpRequestMetaData requestMetaData);

    /**
     * Tracks one request against a {@link RetryBudget}.
     * <p>
     * {@link #tryRetry(int, Throwable)} is called for every failed attempt that is retryable while the request has
     * retries left, and {@link #onSuccess()} once if the request succeeds. Calls for one request never overlap.
     */
    interface RequestBudget {

        /**
         * Whether to retry the request after attempt {@code attempt} failed. A denied retry fails the request with
         * {@code cause}.
         *
         * @param attempt the 1-based number of the attempt that failed. Waiting for the load balancer to become
         * ready is not an attempt.
         * @param cause the failure.
         * @return {@code true} to allow the retry.
         */
        boolean tryRetry(int attempt, Throwable cause);

        /**
         * The request succeeded: its last response was not mapped to an {@link HttpResponseException}.
         */
        void onSuccess();
    }
}
