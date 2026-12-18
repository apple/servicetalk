/*
 * Copyright © 2025-2026 Apple Inc. and the ServiceTalk project authors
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
package io.servicetalk.opentelemetry.http;

import io.servicetalk.concurrent.api.Single;
import io.servicetalk.http.api.HttpResponseMetaData;
import io.servicetalk.http.api.StreamingHttpRequest;
import io.servicetalk.http.api.StreamingHttpResponse;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.instrumentation.api.instrumenter.AttributesExtractor;
import io.opentelemetry.instrumentation.api.instrumenter.Instrumenter;
import io.opentelemetry.instrumentation.api.instrumenter.InstrumenterBuilder;
import io.opentelemetry.instrumentation.api.instrumenter.SpanNameExtractor;
import io.opentelemetry.instrumentation.api.internal.SpanKey;
import io.opentelemetry.instrumentation.api.internal.SpanKeyProvider;
import io.opentelemetry.instrumentation.api.semconv.http.HttpClientAttributesExtractor;
import io.opentelemetry.instrumentation.api.semconv.http.HttpClientMetrics;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerAttributesExtractor;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerMetrics;
import io.opentelemetry.instrumentation.api.semconv.http.HttpSpanNameExtractor;

import java.util.function.Function;
import javax.annotation.Nullable;

import static io.servicetalk.opentelemetry.http.AbstractOpenTelemetryFilter.INSTRUMENTATION_SCOPE_NAME;
import static io.servicetalk.opentelemetry.http.AbstractOpenTelemetryFilter.PEER_SERVICE;
import static io.servicetalk.opentelemetry.http.AbstractOpenTelemetryFilter.withContext;

/**
 * Helper class that encapsulates HTTP-specific OpenTelemetry instrumentation logic.
 * <p>
 * This helper handles the creation of HTTP instrumenters and provides methods to track
 * HTTP requests with proper span lifecycle management and HTTP semantic conventions.
 */
final class HttpInstrumentationHelper extends InstrumentationHelper {

    private static final SpanNameExtractor<RequestInfo> CLIENT_SPAN_NAME_EXTRACTOR = clientSpanNameExtractor();
    static final SpanNameExtractor<RequestInfo> SERVER_SPAN_NAME_EXTRACTOR =
            HttpSpanNameExtractor.create(HttpAttributesGetter.SERVER_INSTANCE);

    private final Instrumenter<RequestInfo, HttpResponseMetaData> instrumenter;
    private final boolean isClient;

    private HttpInstrumentationHelper(boolean isClient, Instrumenter<RequestInfo, HttpResponseMetaData> instrumenter) {
        super(instrumenter);
        this.instrumenter = instrumenter;
        this.isClient = isClient;
    }

    /**
     * Tracks an HTTP request using HTTP-specific OpenTelemetry instrumentation.
     *
     * @param requestHandler function to execute the actual request
     * @param requestInfo the HTTP request and connection info
     * @param parentContext the currently active context
     * @return instrumented response single
     */
    @Override
    Single<StreamingHttpResponse> trackRequest(
            Function<StreamingHttpRequest, Single<StreamingHttpResponse>> requestHandler,
            RequestInfo requestInfo,
            Context parentContext) {
        final Context context = instrumenter.start(parentContext, requestInfo);
        try (Scope unused = context.makeCurrent()) {
            final HttpScopeTracker tracker = isClient ? HttpScopeTracker.client(context, requestInfo, instrumenter) :
                    HttpScopeTracker.server(context, requestInfo, instrumenter);
            try {
                Single<StreamingHttpResponse> response = requestHandler.apply(requestInfo.request());
                return withContext(tracker.track(response), context);
            } catch (Throwable t) {
                tracker.onError(t);
                return Single.failed(t);
            }
        }
    }

    /**
     * Creates an HTTP server instrumentation helper.
     *
     * @param builder OpenTelemetryHttpServiceFilter configuration options
     * @return server instrumentation helper
     */
    static HttpInstrumentationHelper forServer(OpenTelemetryHttpServiceFilter.Builder builder) {
        OpenTelemetry openTelemetry = builder.resolveOpenTelemetry();
        InstrumenterBuilder<RequestInfo, HttpResponseMetaData> serverInstrumenterBuilder =
                Instrumenter.builder(openTelemetry, INSTRUMENTATION_SCOPE_NAME, SERVER_SPAN_NAME_EXTRACTOR);
        serverInstrumenterBuilder.setSpanStatusExtractor(HttpSpanStatusExtractor.SERVER_INSTANCE);

        serverInstrumenterBuilder.addAttributesExtractor(new RouteAtEndAttributesExtractor());
        serverInstrumenterBuilder
                .addAttributesExtractor(HttpServerAttributesExtractor
                        .builder(HttpAttributesGetter.SERVER_INSTANCE)
                        .setCapturedRequestHeaders(builder.capturedRequestHeaders)
                        .setCapturedResponseHeaders(builder.capturedResponseHeaders)
                        .build());
        if (builder.enableMetrics) {
            serverInstrumenterBuilder.addOperationMetrics(HttpServerMetrics.get());
        }

        Instrumenter<RequestInfo, HttpResponseMetaData> instrumenter =
                serverInstrumenterBuilder.buildServerInstrumenter(RequestHeadersPropagatorGetter.INSTANCE);

        return new HttpInstrumentationHelper(false, instrumenter);
    }

    /**
     * Creates an HTTP client instrumentation helper.
     *
     * @param builder OpenTelemetry configuration options
     * @return client instrumentation helper
     */
    static HttpInstrumentationHelper forClient(final OpenTelemetryHttpRequesterFilter.Builder builder) {
        OpenTelemetry openTelemetry = builder.resolveOpenTelemetry();

        InstrumenterBuilder<RequestInfo, HttpResponseMetaData> clientInstrumenterBuilder =
                Instrumenter.builder(openTelemetry, INSTRUMENTATION_SCOPE_NAME, CLIENT_SPAN_NAME_EXTRACTOR);
        clientInstrumenterBuilder
                .setSpanStatusExtractor(HttpSpanStatusExtractor.CLIENT_INSTANCE)
                .addAttributesExtractor(new DeferredHttpClientAttributesExtractor(builder));

        if (builder.enableMetrics) {
            clientInstrumenterBuilder.addOperationMetrics(HttpClientMetrics.get());
        }
        String componentName = builder.componentName;
        if (!componentName.isEmpty()) {
            clientInstrumenterBuilder.addAttributesExtractor(
                    AttributesExtractor.constant(PEER_SERVICE, componentName));
        }

        Instrumenter<RequestInfo, HttpResponseMetaData> instrumenter =
                clientInstrumenterBuilder.buildClientInstrumenter(RequestHeadersPropagatorSetter.INSTANCE);

        return new HttpInstrumentationHelper(true, instrumenter);
    }

    /**
     * Adds {@code http.route} for a route a router published while handling the request, after the span started.
     */
    private static final class RouteAtEndAttributesExtractor
            implements AttributesExtractor<RequestInfo, HttpResponseMetaData> {

        @Override
        public void onStart(final AttributesBuilder attributes, final Context parentContext,
                            final RequestInfo requestInfo) {
        }

        @Override
        public void onEnd(final AttributesBuilder attributes, final Context context, final RequestInfo requestInfo,
                          @Nullable final HttpResponseMetaData responseMetaData, @Nullable final Throwable error) {
            final String route = HttpAttributesGetter.route(requestInfo.request());
            if (route != null) {
                attributes.put(HttpAttributesGetter.HTTP_ROUTE_ATTRIBUTE, route);
            }
        }
    }

    private static final class DeferredHttpClientAttributesExtractor implements
            AttributesExtractor<RequestInfo, HttpResponseMetaData>, SpanKeyProvider {

        private final AttributesExtractor<RequestInfo, HttpResponseMetaData> delegate;

        DeferredHttpClientAttributesExtractor(OpenTelemetryHttpRequesterFilter.Builder builder) {
            this.delegate = HttpClientAttributesExtractor
                    .builder(HttpAttributesGetter.CLIENT_INSTANCE)
                    .setCapturedRequestHeaders(builder.capturedRequestHeaders)
                    .setCapturedResponseHeaders(builder.capturedResponseHeaders)
                    .build();
        }

        @Override
        public void onStart(AttributesBuilder attributes, Context parentContext,
                            RequestInfo requestInfo) {
            // noop: we will defer this until the `onEnd` call.
        }

        @Override
        public void onEnd(AttributesBuilder attributes, Context context,
                          RequestInfo requestInfo, @Nullable HttpResponseMetaData responseMetaData,
                          @Nullable Throwable error) {
            delegate.onStart(attributes, context, requestInfo);
            delegate.onEnd(attributes, context, requestInfo, responseMetaData, error);
        }

        @Override
        public SpanKey internalGetSpanKey() {
            // Wrapping hides the SpanKeyProvider of HttpClientAttributesExtractor. Without a span key the
            // Instrumenter can neither store nor check for a client span, so nested HTTP client spans are not
            // suppressed.
            return SpanKey.HTTP_CLIENT;
        }
    }

    private static SpanNameExtractor<RequestInfo> clientSpanNameExtractor() {
        SpanNameExtractor<RequestInfo> base = HttpSpanNameExtractor.create(HttpAttributesGetter.CLIENT_INSTANCE);
        return requestInfo -> requestInfo.usePhysicalSpanName() ?
                "Physical " + base.extract(requestInfo) : base.extract(requestInfo);
    }
}
