/*
 * Copyright © 2021-2026 Apple Inc. and the ServiceTalk project authors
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

import io.servicetalk.utils.internal.IllegalCharacterException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.servicetalk.buffer.api.CharSequences.newAsciiString;
import static io.servicetalk.buffer.api.Matchers.contentEqualTo;
import static io.servicetalk.http.api.HttpSetCookie.SameSite.Lax;
import static io.servicetalk.http.api.HttpSetCookie.SameSite.None;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DefaultHttpSetCookieTest {

    @Test
    void testEqual() {
        assertThat(new DefaultHttpSetCookie("foo", "bar"),
                is(new DefaultHttpSetCookie("foo", "bar")));
        assertThat(new DefaultHttpSetCookie("foo", "bar").hashCode(),
                is(new DefaultHttpSetCookie("foo", "bar").hashCode()));

        assertThat(new DefaultHttpSetCookie("foo", "bar"),
                   is(new DefaultHttpSetCookie(newAsciiString("foo"), newAsciiString("bar"))));
        assertThat(new DefaultHttpSetCookie("foo", "bar").hashCode(),
                   is(new DefaultHttpSetCookie(newAsciiString("foo"), newAsciiString("bar")).hashCode()));

        // Domain is case-insensitive, other attributes are ignored:
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/", "servicetalk.io", null, 1L, None, true, false, true),
                is(new DefaultHttpSetCookie("foo", "bar", "/", "ServiceTalk.io", null, 2L, Lax, false, true, false)));
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/", "servicetalk.io", null, 1L, None, true, false, true)
                        .hashCode(),
                is(new DefaultHttpSetCookie("foo", "bar", "/", "ServiceTalk.io", null, 2L, Lax, false, true, false)
                        .hashCode()));
    }

    @Test
    void testNotEqual() {
        // Name is case-sensitive:
        assertThat(new DefaultHttpSetCookie("foo", "bar"),
                is(not(new DefaultHttpSetCookie("Foo", "bar"))));
        assertThat(new DefaultHttpSetCookie("foo", "bar").hashCode(),
                is(not(new DefaultHttpSetCookie("fooo", "bar").hashCode())));

        // Value is case-sensitive:
        assertThat(new DefaultHttpSetCookie("foo", "bar"),
                is(not(new DefaultHttpSetCookie("foo", "Bar"))));
        assertThat(new DefaultHttpSetCookie("foo", "bar").hashCode(),
                is(not(new DefaultHttpSetCookie("foo", "barr").hashCode())));

        // Path is case-sensitive:
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/path", "servicetalk.io",
                        null, 1L, None, true, false, true),
                is(not(new DefaultHttpSetCookie("foo", "bar", "/Path", "servicetalk.io",
                        null, 1L, None, true, false, true))));
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/path", "servicetalk.io",
                        null, 1L, None, true, false, true).hashCode(),
                is(not(new DefaultHttpSetCookie("foo", "bar", "/pathh", "servicetalk.io",
                        null, 1L, None, true, false, true).hashCode())));

        // Domain doesn't match:
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/path", "servicetalk.io",
                        null, 1L, None, true, false, true),
                is(not(new DefaultHttpSetCookie("foo", "bar", "/path", "docs.servicetalk.io",
                        null, 1L, None, true, false, true))));
        assertThat(new DefaultHttpSetCookie("foo", "bar", "/path", "servicetalk.io",
                        null, 1L, None, true, false, true).hashCode(),
                is(not(new DefaultHttpSetCookie("foo", "bar", "/path", "docs.servicetalk.io",
                        null, 1L, None, true, false, true).hashCode())));
    }

    @Test
    void testUppercaseNames() {
        String encoded = new DefaultHttpSetCookie("foo", "bar", "myPath", "myDomain", "10", 10L, Lax,
                false, true, true).encoded().toString();
        assertThat(encoded, containsString("Path=myPath"));
        assertThat(encoded, containsString("Domain=myDomain"));
        assertThat(encoded, containsString("Expires=10"));
        assertThat(encoded, containsString("Max-Age=10"));
        assertThat(encoded, containsString("SameSite=Lax"));
        assertThat(encoded, containsString("HttpOnly"));
        assertThat(encoded, containsString("Secure"));
    }

    @Test
    void invalidNameMessage() {
        final IllegalCharacterException e = assertThrows(IllegalCharacterException.class,
                () -> DefaultHttpSetCookie.parseSetCookie("my(name)=value; Path=/", true));
        assertThat(e.getMessage(), is("0x28 ('(') at index=2 of length=8 in set-cookie name 'my(name)', " +
                "expected: TCHAR (any VCHAR except delimiters)"));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: validate={0}")
    @ValueSource(booleans = {true, false})
    void parseSetCookieEmptyExpiresAtEndIsEmpty(boolean validate) {
        HttpSetCookie cookie = DefaultHttpSetCookie.parseSetCookie("foo=bar; Expires=", validate);
        assertThat(cookie.expires(), contentEqualTo(""));
        assertThat(cookie.value(), contentEqualTo("bar"));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: validate={0}")
    @ValueSource(booleans = {true, false})
    void parseSetCookieEmptySameSiteAtEndIsNull(boolean validate) {
        HttpSetCookie cookie = DefaultHttpSetCookie.parseSetCookie("foo=bar; SameSite=", validate);
        assertThat(cookie.sameSite(), is(nullValue()));
        assertThat(cookie.value(), contentEqualTo("bar"));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: validate={0}")
    @ValueSource(booleans = {true, false})
    void parseSetCookieEmptyMaxAgeAtEndThrowsAsBeforeSemicolon(boolean validate) {
        assertThrows(NumberFormatException.class,
                () -> DefaultHttpSetCookie.parseSetCookie("foo=bar; Max-Age=; Path=/", validate));
        assertThrows(NumberFormatException.class,
                () -> DefaultHttpSetCookie.parseSetCookie("foo=bar; Max-Age=", validate));
    }

    @Test
    void getSetCookieEmptyExpiresAtEndIsEmpty() {
        HttpHeaders headers = DefaultHttpHeadersFactory.INSTANCE.newHeaders();
        headers.add("set-cookie", "session=abc; Path=/; Expires=");
        HttpSetCookie cookie = headers.getSetCookie("session");
        assertThat(cookie.path(), contentEqualTo("/"));
        assertThat(cookie.expires(), contentEqualTo(""));
    }
}
