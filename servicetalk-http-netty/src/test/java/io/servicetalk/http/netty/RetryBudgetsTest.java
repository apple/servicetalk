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
import io.servicetalk.http.api.HttpResponseStatus;
import io.servicetalk.http.netty.RetryBudget.RequestBudget;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;

import org.junit.jupiter.api.Test;

import static io.servicetalk.buffer.netty.BufferAllocators.DEFAULT_ALLOCATOR;
import static io.servicetalk.concurrent.internal.DeliberateException.DELIBERATE_EXCEPTION;
import static io.servicetalk.http.api.DefaultHttpHeadersFactory.INSTANCE;
import static io.servicetalk.http.api.HttpProtocolVersion.HTTP_1_1;
import static io.servicetalk.http.api.HttpRequestMethod.GET;
import static io.servicetalk.http.api.HttpResponseStatus.SERVICE_UNAVAILABLE;
import static io.servicetalk.http.api.HttpResponseStatus.TOO_MANY_REQUESTS;
import static io.servicetalk.http.api.StreamingHttpRequests.newRequest;
import static io.servicetalk.http.api.StreamingHttpResponses.newResponse;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RetryBudgetsTest {
    private static final HttpRequestMetaData REQUEST =
            newRequest(GET, "/", HTTP_1_1, INSTANCE.newHeaders(), DEFAULT_ALLOCATOR, INSTANCE);

    @Test
    void tokenBucketRetryTakesCost() {
        TokenBucketRetryBudget budget = tokenBucket(10, 4);
        assertThat(budget.newRequest(REQUEST).tryRetry(1, DELIBERATE_EXCEPTION), is(true));
        assertThat(budget.tokens(), is(6));
    }

    @Test
    void tokenBucketRetryDeniedWhenTooFewTokens() {
        TokenBucketRetryBudget budget = tokenBucket(10, 4);
        RequestBudget request = budget.newRequest(REQUEST);
        assertThat(request.tryRetry(1, DELIBERATE_EXCEPTION), is(true));
        assertThat(request.tryRetry(2, DELIBERATE_EXCEPTION), is(true));
        assertThat(request.tryRetry(3, DELIBERATE_EXCEPTION), is(false));
        assertThat(budget.tokens(), is(2));
    }

    @Test
    void tokenBucketZeroCostRetryAllowedWhenEmpty() {
        TokenBucketRetryBudget budget = (TokenBucketRetryBudget) RetryBudgets.tokenBucket(1,
                (request, cause) -> cause == DELIBERATE_EXCEPTION ? 0 : 1);
        assertThat(budget.newRequest(REQUEST).tryRetry(1, new IllegalStateException()), is(true));
        assertThat(budget.newRequest(REQUEST).tryRetry(1, DELIBERATE_EXCEPTION), is(true));
        assertThat(budget.tokens(), is(0));
    }

    @Test
    void tokenBucketSuccessRefundsLastRetryCost() {
        int[] cost = {3};
        TokenBucketRetryBudget budget = (TokenBucketRetryBudget) RetryBudgets.tokenBucket(10,
                (request, cause) -> cost[0]);
        RequestBudget request = budget.newRequest(REQUEST);
        request.tryRetry(1, DELIBERATE_EXCEPTION);
        cost[0] = 2;
        request.tryRetry(2, DELIBERATE_EXCEPTION);
        assertThat(budget.tokens(), is(5));
        request.onSuccess();
        assertThat(budget.tokens(), is(7));
    }

    @Test
    void tokenBucketSuccessWithoutRetryAddsOneToken() {
        TokenBucketRetryBudget budget = tokenBucket(10, 4);
        budget.newRequest(REQUEST).tryRetry(1, DELIBERATE_EXCEPTION);
        budget.newRequest(REQUEST).onSuccess();
        assertThat(budget.tokens(), is(7));
    }

    @Test
    void tokenBucketSuccessAfterZeroCostRetryAddsOneToken() {
        TokenBucketRetryBudget budget = (TokenBucketRetryBudget) RetryBudgets.tokenBucket(10,
                (request, cause) -> cause == DELIBERATE_EXCEPTION ? 0 : 4);
        budget.newRequest(REQUEST).tryRetry(1, new IllegalStateException());
        RequestBudget request = budget.newRequest(REQUEST);
        request.tryRetry(1, DELIBERATE_EXCEPTION);
        request.onSuccess();
        assertThat(budget.tokens(), is(7));
    }

    @Test
    void tokenBucketSuccessDoesNotExceedCapacity() {
        TokenBucketRetryBudget budget = tokenBucket(10, 4);
        budget.newRequest(REQUEST).onSuccess();
        assertThat(budget.tokens(), is(10));
    }

    @Test
    void tokenBucketFailureAndCancelDoNotRefund() {
        TokenBucketRetryBudget budget = tokenBucket(10, 4);
        RequestBudget failed = budget.newRequest(REQUEST);
        failed.tryRetry(1, DELIBERATE_EXCEPTION);
        failed.onFailure(DELIBERATE_EXCEPTION);
        RequestBudget cancelled = budget.newRequest(REQUEST);
        cancelled.tryRetry(1, DELIBERATE_EXCEPTION);
        cancelled.onCancel();
        assertThat(budget.tokens(), is(2));
    }

    @Test
    void tokenBucketDefaultCosts() {
        TokenBucketRetryBudget budget = (TokenBucketRetryBudget) RetryBudgets.tokenBucket();
        assertThat(budget.tokens(), is(500));
        budget.newRequest(REQUEST).tryRetry(1, responseException(TOO_MANY_REQUESTS));
        assertThat(budget.tokens(), is(495));
        budget.newRequest(REQUEST).tryRetry(1, responseException(SERVICE_UNAVAILABLE));
        assertThat(budget.tokens(), is(481));
        budget.newRequest(REQUEST).tryRetry(1, DELIBERATE_EXCEPTION);
        assertThat(budget.tokens(), is(467));
    }

    @Test
    void tokenBucketNegativeCostThrows() {
        RequestBudget request = RetryBudgets.tokenBucket(10, (req, cause) -> -1).newRequest(REQUEST);
        assertThrows(IllegalArgumentException.class, () -> request.tryRetry(1, DELIBERATE_EXCEPTION));
    }

    @Test
    void tokenBucketNonPositiveCapacityThrows() {
        assertThrows(IllegalArgumentException.class, () -> RetryBudgets.tokenBucket(0, (req, cause) -> 1));
    }

    private static TokenBucketRetryBudget tokenBucket(int capacity, int cost) {
        return (TokenBucketRetryBudget) RetryBudgets.tokenBucket(capacity, (request, cause) -> cost);
    }

    private static HttpResponseException responseException(HttpResponseStatus status) {
        return new HttpResponseException("deliberate",
                newResponse(status, HTTP_1_1, INSTANCE.newHeaders(), DEFAULT_ALLOCATOR, INSTANCE));
    }
}
