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
package io.servicetalk.examples.http.retry;

import io.servicetalk.http.api.HttpClient;
import io.servicetalk.http.api.HttpRequestMetaData;
import io.servicetalk.http.api.HttpResponse;
import io.servicetalk.http.netty.HttpClients;
import io.servicetalk.http.netty.RetryBudget;
import io.servicetalk.http.netty.RetryBudgets;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.RetryCallbacks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;

import static io.servicetalk.http.api.HttpResponseStatus.GATEWAY_TIMEOUT;

/**
 * Retries failed requests like {@link RetryClient}, but limits retries across all requests with a {@link RetryBudget},
 * so a failing server does not receive a retry for every failed request.
 */
public final class RetryBudgetClient {
    public static void main(String[] args) throws Exception {
        // A token bucket of 30 tokens where each retry costs 10: only 3 retries can be in progress before successful
        // requests return tokens. RetryBudgets.tokenBucket() has larger defaults.
        RetryBudget retryBudget = RetryBudgets.tokenBucket(30, (requestMetaData, cause) -> 10);
        try (HttpClient client = HttpClients.forSingleAddress("localhost", 8080)
                .appendClientFilter(new RetryingHttpRequesterFilter.Builder()
                        .responseMapper(metaData -> GATEWAY_TIMEOUT.equals(metaData.status()) ?
                                new HttpResponseException("Retry 504", metaData) : null)
                        .retryResponses((meta, error) -> BackOffPolicy.ofConstantBackoffFullJitter(
                                Duration.ofMillis(10), 2), true)
                        .retryBudget(retryBudget)
                        .onRequestRetry(new RetryCallbacks() {
                            @Override
                            public void beforeRetry(int retryCount, HttpRequestMetaData requestMetaData,
                                                    Throwable cause) {
                                System.out.println("Retrying " + requestMetaData.requestTarget());
                            }

                            @Override
                            public void retryDenied(int retryCount, HttpRequestMetaData requestMetaData,
                                                    Throwable cause) {
                                System.out.println("Retry budget denied a retry of " +
                                        requestMetaData.requestTarget());
                            }
                        })
                        .build())
                .build()) {
            // RetryServer fails every other request, so about half of these fail at once and want a retry. The budget
            // allows 3 of them; the others return the original 504 response.
            List<Future<HttpResponse>> responses = new ArrayList<>();
            for (int i = 0; i < 10; ++i) {
                responses.add(client.request(client.get("/sayHello")).toFuture());
            }
            for (Future<HttpResponse> response : responses) {
                System.out.println(response.get().status());
            }
        }
    }
}
