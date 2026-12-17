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
import io.servicetalk.http.netty.HttpClients;
import io.servicetalk.http.netty.RetryBudgets;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.BackOffPolicy;
import io.servicetalk.http.netty.RetryingHttpRequesterFilter.HttpResponseException;

import java.time.Duration;

import static io.servicetalk.http.api.HttpResponseStatus.GATEWAY_TIMEOUT;
import static io.servicetalk.http.api.HttpSerializers.textSerializerUtf8;

/**
 * Like {@link RetryBudgetClient}, but for a multi-address client, with a retry budget for each host.
 */
public final class RetryBudgetUrlClient {
    public static void main(String[] args) throws Exception {
        try (HttpClient client = HttpClients.forMultiAddressUrl().initializer((scheme, address, builder) ->
                // The initializer runs once per host, so each host gets its own budget and a failing host can't use
                // up the retries of the others. To share one budget across hosts, create it outside the initializer.
                builder.appendClientFilter(new RetryingHttpRequesterFilter.Builder()
                        .responseMapper(metaData -> GATEWAY_TIMEOUT.equals(metaData.status()) ?
                                new HttpResponseException("Retry 504", metaData) : null)
                        .retryResponses((meta, error) -> BackOffPolicy.ofConstantBackoffFullJitter(
                                Duration.ofMillis(10), 2))
                        .retryBudget(RetryBudgets.tokenBucket())
                        .build()))
                .build()) {
            client.request(client.get("http://localhost:8080/sayHello"))
                    .whenOnSuccess(resp -> {
                        System.out.println(resp.toString((name, value) -> value));
                        System.out.println(resp.payloadBody(textSerializerUtf8()));
                    })
                    // This example is demonstrating asynchronous execution, but needs to prevent the main thread from
                    // exiting before the response has been processed. This isn't typical usage for an asynchronous
                    // API but is useful for demonstration purposes.
                    .toFuture().get();
        }
    }
}
