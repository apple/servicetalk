/*
 * Copyright © 2018-2026 Apple Inc. and the ServiceTalk project authors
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
package io.servicetalk.http.utils;

import io.servicetalk.buffer.netty.BufferAllocators;
import io.servicetalk.http.api.DefaultHttpHeadersFactory;
import io.servicetalk.http.api.DefaultStreamingHttpRequestResponseFactory;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpRequestResponseFactory;
import io.servicetalk.transport.api.ConnectionContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.net.ssl.SSLSession;

import static io.servicetalk.http.api.HttpHeaderNames.HOST;
import static io.servicetalk.http.api.HttpProtocolVersion.HTTP_1_1;
import static io.servicetalk.http.api.HttpRequestMethod.CONNECT;
import static io.servicetalk.http.api.HttpRequestMethod.OPTIONS;
import static io.servicetalk.http.utils.HttpRequestUriUtils.getBaseRequestUri;
import static io.servicetalk.http.utils.HttpRequestUriUtils.getEffectiveRequestUri;
import static java.net.InetSocketAddress.createUnresolved;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HttpRequestUriUtilsTest {

    @Mock
    private ConnectionContext ctx;

    private final StreamingHttpRequestResponseFactory reqRespFactory = new DefaultStreamingHttpRequestResponseFactory(
            BufferAllocators.DEFAULT_ALLOCATOR, DefaultHttpHeadersFactory.INSTANCE, HTTP_1_1);

    @ParameterizedTest(name = "{displayName} [{index}]: scheme={0}, authority={1}, target={2}")
    @CsvSource({"http, example.com:8080, /resource?query=value",
            "https, example.com:8443, /resource?query=value",
            "http, [::1]:8080, /resource?query=value",
            "https, [::1]:8443, /resource?query=value",
            "https, example.com:8443, /a%20b?query=%2F",
            "http, example.com:8080, /"})
    void optionsOriginFormPreservesPathAndQuery(String scheme, String authority, String target) {
        StreamingHttpRequest request = reqRespFactory.newRequest(OPTIONS, target).setHeader(HOST, authority);
        assertThat(getEffectiveRequestUri(ctx, request, scheme, null, false),
                is(scheme + "://" + authority + target));
        assertThat(getEffectiveRequestUri(request, scheme, authority, false),
                is(scheme + "://" + authority + target));
        assertThat(getBaseRequestUri(ctx, request, scheme, null, false), is(scheme + "://" + authority + '/'));
        assertThat(request.requestTarget(), is(target));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: target={0}")
    @CsvSource({"http://example.com:8080/resource?query=value", "https://example.com:8443/resource?query=value",
            "https://[::1]:8443/a%20b?query=%2F", "http://example.com/*?query=value"})
    void optionsAbsoluteFormPreservesPathAndQuery(String target) {
        StreamingHttpRequest request = reqRespFactory.newRequest(OPTIONS, target);
        assertThat(getEffectiveRequestUri(ctx, request, null, null, false), is(target));
        assertThat(getEffectiveRequestUri(request, "https", "proxy.example.com:8443", false), is(target));
        assertThat(request.requestTarget(), is(target));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: scheme={0}, authority={1}")
    @CsvSource({"http, [::1]", "https, [::1]", "http, [::1]:8080", "https, [::1]:8443",
            "https, [2001:db8::0.0.0.1]:8443"})
    void originFormWithIpv6HostPreservesBrackets(String scheme, String authority) {
        StreamingHttpRequest request = reqRespFactory.get("/resource?query=value").setHeader(HOST, authority);
        assertThat(getEffectiveRequestUri(ctx, request, scheme, null, false),
                is(scheme + "://" + authority + "/resource?query=value"));
        assertThat(getBaseRequestUri(ctx, request, scheme, null, false), is(scheme + "://" + authority + '/'));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: scheme={0}, host={1}, port={2}, authority={3}")
    @CsvSource({"http, ::1, 80, [::1]", "https, ::1, 443, [::1]", "http, ::1, 8080, [::1]:8080",
            "https, ::1, 8443, [::1]:8443", "https, ::FFFF:0.0.0.1, 8443, [::FFFF:0.0.0.1]:8443"})
    void originFormWithIpv6LocalAddressPreservesBrackets(String scheme, String host, int port, String authority) {
        when(ctx.localAddress()).thenReturn(createUnresolved(host, port));
        StreamingHttpRequest request = reqRespFactory.get("/resource?query=value");
        assertThat(getEffectiveRequestUri(ctx, request, scheme, null, false),
                is(scheme + "://" + authority + "/resource?query=value"));
        assertThat(getBaseRequestUri(ctx, request, scheme, null, false), is(scheme + "://" + authority + '/'));
    }

    @ParameterizedTest(name = "{displayName} [{index}]: scheme={0}")
    @ValueSource(strings = {"http", "https"})
    void getEffectiveRequestUriOriginFormWithDefaultSchemeUsesAuthority(String scheme) {
        StreamingHttpRequest request = new DefaultStreamingHttpRequestResponseFactory(
                BufferAllocators.DEFAULT_ALLOCATOR, DefaultHttpHeadersFactory.INSTANCE, HTTP_1_1, scheme)
                .get("/hello?foo=bar").setHeader(HOST, "example.com:8443");
        assertThat(getEffectiveRequestUri(ctx, request, null, null, false),
                is(scheme + "://example.com:8443/hello?foo=bar"));
        assertThat(getBaseRequestUri(ctx, request, null, null, false), is(scheme + "://example.com:8443/"));
        assertThat(getEffectiveRequestUri(request, "http", "proxy.example.com:8080", false),
                is("http://proxy.example.com:8080/hello?foo=bar"));
    }

    @Test
    void originForm() {
        when(ctx.localAddress()).thenReturn(createUnresolved("my.site.com", 80));

        final StreamingHttpRequest req = reqRespFactory.get("/some/path.html?query");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("http://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:80/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "jdoe@other.site.com:1234", false),
                is("https://jdoe@other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "jdoe@other.site.com:1234", true),
                is("https://jdoe@other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jdoe@other.site.com:1234", false),
                is("http://jdoe@other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jdoe@other.site.com:1234", true),
                is("http://jdoe@other.site.com:1234/some/path.html?query"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("http://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:80/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "jdoe@other.site.com:1234", false),
                is("https://jdoe@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "jdoe@other.site.com:1234", true),
                is("https://jdoe@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jdoe@other.site.com:1234", false),
                is("http://jdoe@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jdoe@other.site.com:1234", true),
                is("http://jdoe@other.site.com:1234/"));
    }

    @Test
    void originFormWithHostHeader() {
        final StreamingHttpRequest req = reqRespFactory.get("/some/path.html?query");
        req.headers().set(HOST, "my.site.com:8080");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("http://my.site.com:8080/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:8080/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234/some/path.html?query"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("http://my.site.com:8080/"));
        assertThat(getBaseRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:8080/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234/"));
    }

    @Test
    void absoluteForm() {
        final StreamingHttpRequest req = reqRespFactory.get("https://my.site.com/some/path.html?query");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jdoe@other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jdoe@other.site.com:1234", true),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jdoe@other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jdoe@other.site.com:1234", true),
                is("https://my.site.com/some/path.html?query"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jdoe@other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jdoe@other.site.com:1234", true),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jdoe@other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jdoe@other.site.com:1234", true),
                is("https://my.site.com/"));
    }

    @Test
    void absoluteFormWithUserInfo() {
        final StreamingHttpRequest req = reqRespFactory.get("https://jdoe@my.site.com/some/path.html?query");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, true),
                is("https://jdoe@my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("https://jdoe@my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("https://my.site.com/some/path.html?query"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("https://jdoe@my.site.com/some/path.html?query"));

        assertThat(getBaseRequestUri(ctx, req, null, null, true),
                is("https://jdoe@my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("https://jdoe@my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("https://jdoe@my.site.com/"));
    }

    @Test
    void authorityForm() {
        when(ctx.sslSession()).thenReturn(mock(SSLSession.class));

        final StreamingHttpRequest req = reqRespFactory.newRequest(CONNECT, "my.site.com:9876");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("https://my.site.com:9876"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", null, false),
                is("http://my.site.com:9876"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "other.site.com:1234", false),
                is("http://other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("https://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("https://jsmith@other.site.com:1234"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("https://my.site.com:9876/"));
        assertThat(getBaseRequestUri(ctx, req, "http", null, false),
                is("http://my.site.com:9876/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "other.site.com:1234", false),
                is("http://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("https://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("https://jsmith@other.site.com:1234/"));
    }

    @Test
    void asteriskForm() {
        when(ctx.localAddress()).thenReturn(createUnresolved("my.site.com", 443));
        when(ctx.sslSession()).thenReturn(mock(SSLSession.class));

        final StreamingHttpRequest req = reqRespFactory.newRequest(OPTIONS, "*");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("https://my.site.com"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", null, false),
                is("http://my.site.com:443"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "other.site.com:1234", false),
                is("http://other.site.com:1234"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("https://my.site.com/"));
        assertThat(getBaseRequestUri(ctx, req, "http", null, false),
                is("http://my.site.com:443/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("https://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "other.site.com:1234", false),
                is("http://other.site.com:1234/"));
    }

    @Test
    void asteriskFormWithHostHeader() {
        final StreamingHttpRequest req = reqRespFactory.newRequest(OPTIONS, "*");
        req.headers().set(HOST, "my.site.com:8080");

        assertThat(getEffectiveRequestUri(ctx, req, null, null, false),
                is("http://my.site.com:8080"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:8080"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234"));
        assertThat(getEffectiveRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234"));

        assertThat(getBaseRequestUri(ctx, req, null, null, false),
                is("http://my.site.com:8080/"));
        assertThat(getBaseRequestUri(ctx, req, "https", null, false),
                is("https://my.site.com:8080/"));
        assertThat(getBaseRequestUri(ctx, req, null, "other.site.com:1234", false),
                is("http://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "https", "other.site.com:1234", false),
                is("https://other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, "http", "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", false),
                is("http://jsmith@other.site.com:1234/"));
        assertThat(getBaseRequestUri(ctx, req, null, "jsmith@other.site.com:1234", true),
                is("http://jsmith@other.site.com:1234/"));
    }

    @Test
    void unsupportedFixedSchemeEffectiveRequestUri() {
        final StreamingHttpRequest req = reqRespFactory.get("/some/path.html?query");
        assertThrows(IllegalArgumentException.class,
                     () -> getEffectiveRequestUri(ctx, req, "ftp", null, false));
    }

    @Test
    void unsupportedFixedSchemeBaseUri() {
        final StreamingHttpRequest req = reqRespFactory.get("/some/path.html?query");
        assertThrows(IllegalArgumentException.class,
                     () -> getBaseRequestUri(ctx, req, "ftp", null, false));
    }
}
