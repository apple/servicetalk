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
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;

import java.util.function.ToIntBiFunction;

import static io.servicetalk.http.api.HttpResponseStatus.TOO_MANY_REQUESTS;
import static io.servicetalk.utils.internal.NumberUtils.ensurePositive;
import static java.util.Objects.requireNonNull;

/**
 * Factories for {@link RetryBudget}s.
 */
public final class RetryBudgets {

    private static final int DEFAULT_CAPACITY = 500;
    private static final int DEFAULT_THROTTLED_RETRY_COST = 5;
    private static final int DEFAULT_RETRY_COST = 14;
    private static final ToIntBiFunction<HttpRequestMetaData, Throwable> DEFAULT_RETRY_COST_FUNCTION =
            (requestMetaData, cause) -> cause instanceof HttpResponseException &&
                    ((HttpResponseException) cause).metaData().status().code() == TOO_MANY_REQUESTS.code() ?
                    DEFAULT_THROTTLED_RETRY_COST : DEFAULT_RETRY_COST;

    private RetryBudgets() {
        // no instances
    }

    /**
     * A {@link #tokenBucket(int, ToIntBiFunction) token bucket} of 500 tokens, where a retry after a
     * {@link HttpResponseException} with status {@link io.servicetalk.http.api.HttpResponseStatus#TOO_MANY_REQUESTS}
     * costs 5 tokens and any other retry costs 14. Only that status identifies throttling: the filter does not see the
     * response body.
     *
     * @return a new {@link RetryBudget}.
     */
    public static RetryBudget tokenBucket() {
        return tokenBucket(DEFAULT_CAPACITY, DEFAULT_RETRY_COST_FUNCTION);
    }

    /**
     * A token bucket that starts full. A retry takes {@code retryCost} tokens and is denied if fewer remain. A
     * request that succeeds returns the tokens its last retry took, or one token if it was not retried, up to
     * {@code capacity}.
     *
     * @param capacity the maximum number of tokens.
     * @param retryCost maps a request and the failure that triggers its retry to the retry's non-negative cost in
     * tokens.
     * @return a new {@link RetryBudget}.
     */
    public static RetryBudget tokenBucket(final int capacity,
                                          final ToIntBiFunction<HttpRequestMetaData, Throwable> retryCost) {
        return new TokenBucketRetryBudget(ensurePositive(capacity, "capacity"), requireNonNull(retryCost));
    }
}
