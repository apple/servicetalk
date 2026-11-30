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
 * Implementations must be thread-safe, and must neither block nor throw.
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
     * For every failed attempt, {@link #attemptFailed(int, Throwable)} is called, followed by
     * {@link #tryRetry(int, Throwable)} if the failure is retryable and the request has retries left. The request
     * ends with exactly one of {@link #onSuccess()}, {@link #onFailure(Throwable)} or {@link #onCancel()}. Calls for
     * one request never overlap, and none follow its end.
     */
    interface RequestBudget {

        /**
         * An attempt failed. Waiting for the load balancer to become ready is not an attempt.
         *
         * @param attempt the 1-based number of the attempt that failed.
         * @param cause the failure.
         */
        default void attemptFailed(int attempt, Throwable cause) {
        }

        /**
         * Whether to retry the request after attempt {@code attempt} failed. A denied retry fails the request with
         * {@code cause}.
         *
         * @param attempt the 1-based number of the attempt that failed.
         * @param cause the failure.
         * @return {@code true} to allow the retry.
         */
        boolean tryRetry(int attempt, Throwable cause);

        /**
         * The request succeeded.
         */
        void onSuccess();

        /**
         * The request failed.
         *
         * @param cause the last failure. An {@link HttpResponseException} if the last response was mapped to one,
         * even when the response is returned to the caller.
         */
        void onFailure(Throwable cause);

        /**
         * The request was cancelled.
         */
        void onCancel();
    }
}
