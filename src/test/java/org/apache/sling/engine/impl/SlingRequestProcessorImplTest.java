/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.sling.engine.impl;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.security.AccessControlException;
import java.util.Collections;

import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.sling.api.SlingException;
import org.apache.sling.api.SlingJakartaHttpServletRequest;
import org.apache.sling.api.SlingJakartaHttpServletResponse;
import org.apache.sling.api.SlingServletException;
import org.apache.sling.api.request.RequestProgressTracker;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceMetadata;
import org.apache.sling.api.resource.ResourceNotFoundException;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.servlets.JakartaErrorHandler;
import org.apache.sling.api.servlets.ServletResolver;
import org.apache.sling.engine.impl.filter.FilterHandle;
import org.apache.sling.engine.impl.filter.ServletFilterManager;
import org.apache.sling.engine.impl.filter.ServletFilterManager.FilterChainType;
import org.apache.sling.engine.impl.parameters.SlingParameterParseException;
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.apache.sling.testing.mock.osgi.junit.OsgiContext;
import org.jetbrains.annotations.NotNull;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceRegistration;

import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link SlingRequestProcessorImpl}, in particular the
 * {@code SlingParameterParseException} to HTTP 400 mapping performed in
 * {@code doProcessRequest} (regression tests for SLING-13364 and
 * SLING-13138).
 */
public class SlingRequestProcessorImplTest {

    @Rule
    public final OsgiContext context = new OsgiContext();

    private SlingRequestProcessorImpl processor;
    private ServletFilterManager filterManager;
    private SlingJakartaHttpServletRequest request;
    private SlingJakartaHttpServletResponse response;
    private StringWriter responseBody;

    @Before
    public void setup() throws Exception {
        processor = new SlingRequestProcessorImpl();

        filterManager = mock(ServletFilterManager.class);
        when(filterManager.getFilters(FilterChainType.ERROR)).thenReturn(new FilterHandle[0]);
        setField(processor, "filterManager", filterManager);

        request = mock(SlingJakartaHttpServletRequest.class);
        when(request.getRequestProgressTracker()).thenReturn(mock(RequestProgressTracker.class));
        when(request.getRequestURI()).thenReturn("/test");

        response = mock(SlingJakartaHttpServletResponse.class);
        responseBody = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(responseBody));
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    public void testHandleErrorWithNullMessageStillSetsStatus() throws Exception {
        when(request.getHeader("Accept")).thenReturn("text/html");

        processor.handleError(SC_BAD_REQUEST, null, request, response);

        verify(response).setStatus(SC_BAD_REQUEST);
        responseBody.flush();
        assertTrue(responseBody.toString().contains(String.valueOf(SC_BAD_REQUEST)));
    }

    /**
     * End-to-end regression test for SLING-13364: a
     * {@link SlingParameterParseException} raised while servicing a request
     * (here simulated by the resolved servlet, standing in for the parameter
     * parsing that {@code RequestData.service} triggers indirectly) must be
     * caught by {@code doProcessRequest} and mapped to a 400 response,
     * instead of propagating as a server error or being swallowed.
     */
    @Test
    public void testDoProcessRequestMapsSlingParameterParseExceptionToBadRequest() throws Exception {
        assertDoProcessRequestMapsExceptionToBadRequest(
                new SlingParameterParseException("Error parsing query string", new IllegalArgumentException("bad")),
                "Error parsing query string");
    }

    /**
     * {@link SlingParameterParseException} raised while servicing a request
     * (here simulated by the resolved servlet, standing in for the parameter
     * limit check that {@code RequestData.service} triggers indirectly via
     * {@code ParameterMap.addParameter}) must be caught by
     * {@code doProcessRequest} and mapped to a 400 response, instead of
     * propagating as a server error.
     */
    @Test
    public void testDoProcessRequestMapsParameterLimitExceptionToBadRequest() throws Exception {
        assertDoProcessRequestMapsExceptionToBadRequest(
                new SlingParameterParseException("Too many name/value pairs, limit is 10000", null),
                "Too many name/value pairs");
    }

    private void assertDoProcessRequestMapsExceptionToBadRequest(
            final RuntimeException exceptionToThrow, final String expectedMessageFragment) throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(false);
        final StringWriter writer = new StringWriter();
        when(httpServletResponse.getWriter()).thenReturn(new PrintWriter(writer));

        processRequestWithFailingServlet(exceptionToThrow, httpServletResponse);

        verify(httpServletResponse).setStatus(SC_BAD_REQUEST);
        writer.flush();
        assertTrue(writer.toString().contains(expectedMessageFragment));
    }

    @Test
    public void testDoProcessRequestRethrowsIOExceptionWhenResponseIsCommitted() throws Exception {
        final IOException failure = new IOException("failure");

        assertSame(failure, assertRethrownWhenCommitted(failure, IOException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsRuntimeExceptionWhenResponseIsCommitted() throws Exception {
        final IllegalStateException failure = new IllegalStateException("failure");

        assertSame(failure, assertRethrownWhenCommitted(failure, IllegalStateException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsServletExceptionWhenResponseIsCommitted() throws Exception {
        final ServletException failure = new ServletException("failure");

        assertSame(
                failure,
                assertRethrownWhenCommitted(failure, SlingServletException.class)
                        .getCause());
    }

    @Test
    public void testDoProcessRequestRethrowsCauseOfSlingExceptionWhenResponseIsCommitted() throws Exception {
        final IllegalStateException cause = new IllegalStateException("failure");

        assertSame(
                cause, assertRethrownWhenCommitted(new SlingException("wrapped", cause), IllegalStateException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsResourceNotFoundExceptionWhenResponseIsCommitted() throws Exception {
        final ResourceNotFoundException failure = new ResourceNotFoundException("/content/test", "failure");

        assertSame(failure, assertRethrownWhenCommitted(failure, ResourceNotFoundException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsFileNotFoundExceptionWhenResponseIsCommitted() throws Exception {
        final FileNotFoundException failure = new FileNotFoundException("failure");

        assertSame(failure, assertRethrownWhenCommitted(failure, FileNotFoundException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsAccessControlExceptionWhenResponseIsCommitted() throws Exception {
        final AccessControlException failure = new AccessControlException("failure");

        assertSame(failure, assertRethrownWhenCommitted(failure, AccessControlException.class));
    }

    @Test
    public void testDoProcessRequestRethrowsSlingParameterParseExceptionWhenResponseIsCommitted() throws Exception {
        final SlingParameterParseException failure = new SlingParameterParseException("failure", null);

        assertSame(failure, assertRethrownWhenCommitted(failure, SlingParameterParseException.class));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendRedirect() throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(true);
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    ((HttpServletResponse) invocation.getArgument(1)).sendRedirect("/content/other");
                    throw new IOException("failure");
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(servlet, httpServletResponse);

        verify(httpServletResponse).sendRedirect("/content/other");
    }

    @Test
    public void testDoProcessRequestRendersErrorWhenResponseIsNotCommitted() throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(false);
        when(httpServletResponse.getWriter()).thenReturn(new PrintWriter(new StringWriter()));

        processRequestWithFailingServlet(new IOException("failure"), httpServletResponse);

        verify(httpServletResponse).setStatus(SC_INTERNAL_SERVER_ERROR);
    }

    /**
     * Once the response is committed, the error can no longer be reported with a status code or an
     * error page. The exception must reach the servlet container, so that it aborts the response
     * instead of completing it normally, and the client can detect that the response is incomplete.
     */
    private <T extends Throwable> T assertRethrownWhenCommitted(final Throwable failure, final Class<T> expectedType)
            throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(true);

        final T thrown =
                assertThrows(expectedType, () -> processRequestWithFailingServlet(failure, httpServletResponse));

        verify(httpServletResponse, never()).reset();
        verify(httpServletResponse, never()).setStatus(anyInt());
        return thrown;
    }

    private static HttpServletResponse mockHttpServletResponse(final boolean committed) {
        final HttpServletResponse httpServletResponse = mock(HttpServletResponse.class);
        when(httpServletResponse.isCommitted()).thenReturn(committed);
        return httpServletResponse;
    }

    private void processRequestWithFailingServlet(
            final Throwable exceptionToThrow, final HttpServletResponse httpServletResponse) throws Exception {
        final Servlet servlet = mock(Servlet.class);
        doThrow(exceptionToThrow).when(servlet).service(any(ServletRequest.class), any(ServletResponse.class));
        processRequest(servlet, httpServletResponse);
    }

    private void processRequest(final Servlet servlet, final HttpServletResponse httpServletResponse) throws Exception {
        final Resource resource = getMockedResource("/content/test");

        final ResourceResolver resourceResolver = mock(ResourceResolver.class);
        when(resourceResolver.resolve(any(HttpServletRequest.class), anyString()))
                .thenReturn(resource);

        final ServletResolver servletResolver = mock(ServletResolver.class);
        when(servletResolver.resolve(any(SlingJakartaHttpServletRequest.class))).thenReturn(servlet);
        setField(processor, "servletResolver", servletResolver);

        // no request/component filters: the chain falls straight through to
        // the resolved servlet, whose service() call raises the exception
        when(filterManager.getFilters(FilterChainType.REQUEST)).thenReturn(new FilterHandle[0]);
        when(filterManager.getFilters(FilterChainType.COMPONENT)).thenReturn(new FilterHandle[0]);

        final HttpServletRequest httpServletRequest = mock(HttpServletRequest.class);
        when(httpServletRequest.getRequestURI()).thenReturn("/content/test");
        when(httpServletRequest.getRequestURL()).thenReturn(new StringBuffer("http://localhost/content/test"));
        when(httpServletRequest.getContextPath()).thenReturn("");
        when(httpServletRequest.getServletPath()).thenReturn("");
        when(httpServletRequest.getMethod()).thenReturn("GET");
        when(httpServletRequest.getHeader("Accept")).thenReturn("text/html");

        processor.doProcessRequest(httpServletRequest, httpServletResponse, resourceResolver);
    }

    private static @NotNull Resource getMockedResource(final @NotNull String path) {
        final Resource resource = mock(Resource.class);
        when(resource.getPath()).thenReturn(path);
        final ResourceMetadata resourceMetadata = mock(ResourceMetadata.class);
        when(resource.getResourceMetadata()).thenReturn(resourceMetadata);
        when(resourceMetadata.getResolutionPathInfo()).thenReturn(path);
        return resource;
    }

    // ---------- error handler service wiring (DS reference targets) ----------

    private static SlingJakartaHttpServletRequest anyRequest() {
        return any(SlingJakartaHttpServletRequest.class);
    }

    private static SlingJakartaHttpServletResponse anyResponse() {
        return any(SlingJakartaHttpServletResponse.class);
    }

    private SlingRequestProcessorImpl activateProcessorWithOsgi(final Object... config) {
        context.registerService(ServletResolver.class, mock(ServletResolver.class));
        context.registerService(ServletFilterManager.class, filterManager);
        context.registerService(RequestProcessorMBeanImpl.class, mock(RequestProcessorMBeanImpl.class));
        return context.registerInjectActivateService(SlingRequestProcessorImpl.class, config);
    }

    @Test
    public void testNamedErrorHandlerIsNotBoundAsDefaultErrorHandler() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        final JakartaErrorHandler nonHtml = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main, Constants.SERVICE_RANKING, 0);
        // higher ranking, but must not replace the default handler as it is a named one
        context.registerService(
                JakartaErrorHandler.class,
                nonHtml,
                Constants.SERVICE_RANKING,
                1000,
                JakartaErrorHandler.PROPERTY_NAME,
                JakartaErrorHandler.NAME_NONHTML);
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi();

        when(request.getHeader("Accept")).thenReturn("text/html");
        osgiProcessor.handleError(404, "not found", request, response);

        verify(main).handleError(eq(404), eq("not found"), anyRequest(), anyResponse());
        verifyNoInteractions(nonHtml);
    }

    @Test
    public void testNamedNonHtmlErrorHandlerIsUsedForNonHtmlRequests() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main);
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi();

        // registered after activation: dynamic binding
        final JakartaErrorHandler nonHtml = mock(JakartaErrorHandler.class);
        context.registerService(
                JakartaErrorHandler.class,
                nonHtml,
                JakartaErrorHandler.PROPERTY_NAME,
                JakartaErrorHandler.NAME_NONHTML);

        when(request.getHeader("Accept")).thenReturn("application/json");
        osgiProcessor.handleError(404, "not found", request, response);

        verify(nonHtml).handleError(eq(404), eq("not found"), anyRequest(), anyResponse());
        verifyNoInteractions(main);
    }

    @Test
    public void testUnregisteringNonHtmlErrorHandlerFallsBackToDefaultErrorHandler() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        final JakartaErrorHandler nonHtml = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main);
        final ServiceRegistration<JakartaErrorHandler> reg = context.bundleContext()
                .registerService(
                        JakartaErrorHandler.class,
                        nonHtml,
                        new java.util.Hashtable<>(Collections.singletonMap(
                                JakartaErrorHandler.PROPERTY_NAME, JakartaErrorHandler.NAME_NONHTML)));
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi();

        reg.unregister();
        when(request.getHeader("Accept")).thenReturn("application/json");
        osgiProcessor.handleError(404, "not found", request, response);

        verify(main).handleError(eq(404), eq("not found"), anyRequest(), anyResponse());
        verifyNoInteractions(nonHtml);
    }

    @Test
    public void testDefaultNonHtmlErrorHandlerComponentIsUsedForNonHtmlRequests() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main);
        // registered with the component properties from its DS metadata
        context.registerInjectActivateService(DefaultNonHtmlErrorHandler.class);
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi();

        when(request.getHeader("Accept")).thenReturn("application/json");
        osgiProcessor.handleError(404, "not found", request, response);

        verify(response).setStatus(404);
        verify(response).setContentLength(0);
        verifyNoInteractions(main);
        responseBody.flush();
        assertTrue(responseBody.toString().isEmpty());
    }

    @Test
    public void testDisabledAcceptHeaderCheckUsesDefaultErrorHandlerForNonHtmlRequests() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        final JakartaErrorHandler nonHtml = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main);
        context.registerService(
                JakartaErrorHandler.class,
                nonHtml,
                JakartaErrorHandler.PROPERTY_NAME,
                JakartaErrorHandler.NAME_NONHTML);
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi("enable.accept.header.check", false);

        when(request.getHeader("Accept")).thenReturn("application/json");
        osgiProcessor.handleError(404, "not found", request, response);

        verify(main).handleError(eq(404), eq("not found"), anyRequest(), anyResponse());
        verifyNoInteractions(nonHtml);
    }

    @Test
    public void testAcceptHeaderCheckCanBeToggledByModifyingConfiguration() throws Exception {
        final JakartaErrorHandler main = mock(JakartaErrorHandler.class);
        final JakartaErrorHandler nonHtml = mock(JakartaErrorHandler.class);
        context.registerService(JakartaErrorHandler.class, main);
        context.registerService(
                JakartaErrorHandler.class,
                nonHtml,
                JakartaErrorHandler.PROPERTY_NAME,
                JakartaErrorHandler.NAME_NONHTML);
        final SlingRequestProcessorImpl osgiProcessor = activateProcessorWithOsgi();
        when(request.getHeader("Accept")).thenReturn("application/json");

        // enabled by default
        osgiProcessor.handleError(404, "not found", request, response);
        verify(nonHtml).handleError(eq(404), eq("not found"), anyRequest(), anyResponse());

        MockOsgi.modified(osgiProcessor, context.bundleContext(), "enable.accept.header.check", false);
        osgiProcessor.handleError(410, "gone", request, response);
        verify(main).handleError(eq(410), eq("gone"), anyRequest(), anyResponse());
        verify(nonHtml, never()).handleError(eq(410), eq("gone"), anyRequest(), anyResponse());

        MockOsgi.modified(osgiProcessor, context.bundleContext(), "enable.accept.header.check", true);
        osgiProcessor.handleError(403, "forbidden", request, response);
        verify(nonHtml).handleError(eq(403), eq("forbidden"), anyRequest(), anyResponse());
        verify(main, never()).handleError(eq(403), eq("forbidden"), anyRequest(), anyResponse());
    }
}
