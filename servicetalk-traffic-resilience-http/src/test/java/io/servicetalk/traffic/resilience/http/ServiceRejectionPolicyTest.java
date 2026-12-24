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
package io.servicetalk.traffic.resilience.http;

import io.servicetalk.circuit.breaker.api.CircuitBreaker;
import io.servicetalk.http.api.DefaultHttpHeadersFactory;
import io.servicetalk.http.api.HttpResponseMetaData;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.stream.Stream;

import static io.servicetalk.http.api.HttpHeaderNames.RETRY_AFTER;
import static io.servicetalk.http.api.HttpProtocolVersion.HTTP_1_1;
import static io.servicetalk.http.api.HttpResponseMetaDataFactory.newResponseMetaData;
import static io.servicetalk.http.api.HttpResponseStatus.SERVICE_UNAVAILABLE;
import static java.time.Duration.ofMillis;
import static java.time.Duration.ofNanos;
import static java.time.Duration.ofSeconds;
import static java.time.temporal.ChronoUnit.FOREVER;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasToString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceRejectionPolicyTest {

    private static Stream<Arguments> remainingToRetryAfter() {
        return Stream.of(
                Arguments.of(Duration.ZERO, "0"),
                Arguments.of(ofNanos(1), "1"),
                Arguments.of(ofMillis(1), "1"),
                Arguments.of(ofMillis(900), "1"),
                Arguments.of(ofSeconds(1), "1"),
                Arguments.of(ofMillis(1001), "2"),
                Arguments.of(ofMillis(59_999), "60"),
                Arguments.of(ofSeconds(60), "60"),
                // A breaker is free to report these. The header must stay a non-negative number and must not throw.
                Arguments.of(ofNanos(-1), "0"),
                Arguments.of(ofSeconds(-1), "0"),
                Arguments.of(FOREVER.getDuration(), String.valueOf(Long.MAX_VALUE)));
    }

    @ParameterizedTest(name = "{displayName} [{index}] remaining={0} retryAfter={1}")
    @MethodSource("remainingToRetryAfter")
    void retryAfterHintOfBreakerRoundsUp(final Duration remaining, final String retryAfter) {
        final CircuitBreaker breaker = mock(CircuitBreaker.class);
        when(breaker.remainingDurationInOpenState()).thenReturn(remaining);
        final HttpResponseMetaData response = newResponseMetaData(HTTP_1_1, SERVICE_UNAVAILABLE,
                DefaultHttpHeadersFactory.INSTANCE.newHeaders());

        ServiceRejectionPolicy.retryAfterHintOfBreaker().accept(response, new StateContext(breaker));

        assertThat(response.headers().get(RETRY_AFTER), hasToString(retryAfter));
    }
}
