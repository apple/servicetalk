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
package io.servicetalk.http.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.servicetalk.http.api.UriUtils.decodeComponent;
import static io.servicetalk.http.api.UriUtils.decodeQueryParams;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UriUtilsTest {

    @Test
    void decodeComponentDecodesMixedEscapesOnlyOnce() {
        assertThat(decodeComponent("a%252F%F0%9F%8D%B5+b", UTF_8), is("a%2F\uD83C\uDF75+b"));
    }

    @ParameterizedTest(name = "{displayName} [{index}] component={0}")
    @ValueSource(strings = {"a%20b%2", "a%20b%GG"})
    void decodeComponentReportsOriginalIndexAfterValidEscape(String component) {
        IllegalArgumentException cause = assertThrows(IllegalArgumentException.class,
                () -> decodeComponent(component, UTF_8));
        assertThat(cause.getMessage(), endsWith("index 5"));
    }

    @ParameterizedTest(name = "{displayName} [{index}] query={0}")
    @ValueSource(strings = {"a=1&b=2", "a=1&b=2&", "a=1;b=2", "?a=1&b=2#f", "a=1&&b=2"})
    void decodeQueryParamsAcceptsMaxParams(String query) {
        Map<String, List<String>> params = decodeQueryParams(query, UTF_8, 2);
        assertThat(params.keySet(), contains("a", "b"));
        assertThat(params.get("a"), is(singletonList("1")));
        assertThat(params.get("b"), is(singletonList("2")));
    }

    @Test
    void decodeQueryParamsAcceptsSingleParamWithMaxOne() {
        assertThat(decodeQueryParams("a=1", UTF_8, 1).keySet(), contains("a"));
    }

    @ParameterizedTest(name = "{displayName} [{index}] query={0}")
    @ValueSource(strings = {"a=1&b=2&c=3", "a=1&b=2&c=3&"})
    void decodeQueryParamsThrowsIfMoreThanMaxParams(String query) {
        assertThrows(IllegalStateException.class, () -> decodeQueryParams(query, UTF_8, 2));
    }
}
