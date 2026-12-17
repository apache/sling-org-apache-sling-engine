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
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.Filter;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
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
import org.apache.sling.engine.impl.filter.SlingFilterChainHelper;
import org.apache.sling.engine.impl.parameters.ParameterSupport;
import org.apache.sling.engine.impl.parameters.SlingParameterParseException;
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.apache.sling.testing.mock.osgi.junit.OsgiContext;
import org.jetbrains.annotations.NotNull;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.stubbing.Answer;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceRegistration;

import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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

    // SlingRequestProcessorImpl has a dedicated catch (AccessControlException) branch (SLING-319, 403 handling),
    // so this test must throw exactly that type even though the class is deprecated for removal
    @SuppressWarnings("removal")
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
    public void testDoProcessRequestRendersErrorWhenResponseIsNotCommitted() throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(false);
        when(httpServletResponse.getWriter()).thenReturn(new PrintWriter(new StringWriter()));

        processRequestWithFailingServlet(new IOException("failure"), httpServletResponse);

        verify(httpServletResponse).setStatus(SC_INTERNAL_SERVER_ERROR);
    }

    @Test
    public void testDoProcessRequestRethrowsWhenSendRedirectIsRejected() throws Exception {
        assertRejectedRedirectPropagates(response -> response.sendRedirect("/content/other"));
    }

    @Test
    public void testDoProcessRequestRethrowsWhenSendRedirectWithStatusIsRejected() throws Exception {
        assertRejectedRedirectPropagates(response -> response.sendRedirect("/content/other", 302));
    }

    @Test
    public void testDoProcessRequestRethrowsWhenSendRedirectWithClearBufferIsRejected() throws Exception {
        assertRejectedRedirectPropagates(response -> response.sendRedirect("/content/other", true));
    }

    @Test
    public void testDoProcessRequestRethrowsWhenSendRedirectWithStatusAndClearBufferIsRejected() throws Exception {
        assertRejectedRedirectPropagates(response -> response.sendRedirect("/content/other", 302, true));
    }

    @Test
    public void testDoProcessRequestRethrowsWhenErrorFilterFailsAfterCommit() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final IOException failure = new IOException("error filter failed after flush");
        final Filter filter = mock(Filter.class);
        doAnswer(invocation -> {
                    final ServletResponse current = invocation.getArgument(1);
                    current.flushBuffer();
                    throw failure;
                })
                .when(filter)
                .doFilter(any(), any(), any());
        final SlingFilterChainHelper errorFilters = new SlingFilterChainHelper();
        errorFilters.addFilter(filter, null, null, 1, 0, "test", null);
        when(filterManager.getFilters(FilterChainType.ERROR)).thenReturn(errorFilters.getFilters());
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    assertFalse(current.isCommitted());
                    current.sendError(503, "failed error rendering");
                    return null;
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        assertSame(failure, assertThrows(IOException.class, () -> processRequest(servlet, httpServletResponse)));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendRedirect() throws Exception {
        assertCompletedRedirectSuppressesLaterFailure(response -> response.sendRedirect("/content/other"));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendRedirectWithStatus() throws Exception {
        assertCompletedRedirectSuppressesLaterFailure(response -> response.sendRedirect("/content/other", 307));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendRedirectWithClearBuffer() throws Exception {
        assertCompletedRedirectSuppressesLaterFailure(response -> response.sendRedirect("/content/other", true));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendRedirectWithStatusAndClearBuffer() throws Exception {
        assertCompletedRedirectSuppressesLaterFailure(response -> response.sendRedirect("/content/other", 307, true));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterSendError() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final JakartaErrorHandler handler = registerCommittingErrorHandler();
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    assertFalse(current.isCommitted());
                    current.sendError(503, "complete error");
                    assertTrue(current.isCommitted());
                    throw new IOException("failure after successful sendError");
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(servlet, httpServletResponse);

        verify(handler).handleError(eq(503), eq("complete error"), anyRequest(), anyResponse());
        verify(httpServletResponse).flushBuffer();
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterNestedSendError() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final JakartaErrorHandler handler = registerCommittingErrorHandler();
        final Servlet innerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "complete nested error");
                    assertTrue(current.isCommitted());
                    return null;
                })
                .when(innerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));
        final ServletResolver innerResolver = mock(ServletResolver.class);
        when(innerResolver.resolve(any(SlingJakartaHttpServletRequest.class))).thenReturn(innerServlet);
        final Servlet outerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final SlingJakartaHttpServletRequest currentRequest = invocation.getArgument(0);
                    final HttpServletResponse currentResponse = invocation.getArgument(1);
                    setField(processor, "servletResolver", innerResolver);
                    processor.processRequest(currentRequest, currentResponse, currentRequest.getResourceResolver());
                    verify(handler).handleError(eq(503), eq("complete nested error"), anyRequest(), anyResponse());
                    assertTrue(currentResponse.isCommitted());
                    throw new IOException("failure after complete nested error");
                })
                .when(outerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(outerServlet, httpServletResponse);
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowAfterNestedSendErrorThroughForwardingWrapper() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final JakartaErrorHandler handler = registerCommittingErrorHandler();
        final Servlet innerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "forwarded nested error");
                    assertTrue(current.isCommitted());
                    return null;
                })
                .when(innerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));
        final ServletResolver innerResolver = mock(ServletResolver.class);
        when(innerResolver.resolve(any(SlingJakartaHttpServletRequest.class))).thenReturn(innerServlet);
        final Servlet outerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final SlingJakartaHttpServletRequest currentRequest = invocation.getArgument(0);
                    final HttpServletResponse currentResponse = invocation.getArgument(1);
                    final HttpServletResponseWrapper forwarding = new HttpServletResponseWrapper(currentResponse);
                    setField(processor, "servletResolver", innerResolver);
                    processor.processRequest(currentRequest, forwarding, currentRequest.getResourceResolver());
                    verify(handler).handleError(eq(503), eq("forwarded nested error"), anyRequest(), anyResponse());
                    assertTrue(currentResponse.isCommitted());
                    throw new IOException("failure after forwarded nested error");
                })
                .when(outerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(outerServlet, httpServletResponse);
    }

    @Test
    public void testDoProcessRequestRethrowsAfterNestedSendErrorIntoCapturingWrapper() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final JakartaErrorHandler handler = registerCommittingErrorHandler();
        final IOException failure = new IOException("failure after captured nested error");
        final Servlet innerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "captured nested error");
                    assertTrue(current.isCommitted());
                    return null;
                })
                .when(innerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));
        final ServletResolver innerResolver = mock(ServletResolver.class);
        when(innerResolver.resolve(any(SlingJakartaHttpServletRequest.class))).thenReturn(innerServlet);
        final Servlet outerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final SlingJakartaHttpServletRequest currentRequest = invocation.getArgument(0);
                    final HttpServletResponse currentResponse = invocation.getArgument(1);
                    final CapturingResponse capture = new CapturingResponse(currentResponse);
                    setField(processor, "servletResolver", innerResolver);
                    processor.processRequest(currentRequest, capture, currentRequest.getResourceResolver());
                    verify(handler).handleError(eq(503), eq("captured nested error"), anyRequest(), anyResponse());
                    assertTrue(capture.isCommitted());
                    assertFalse(currentResponse.isCommitted());
                    currentResponse.flushBuffer();
                    throw failure;
                })
                .when(outerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        assertSame(failure, assertThrows(IOException.class, () -> processRequest(outerServlet, httpServletResponse)));
    }

    @Test
    public void testDoProcessRequestRethrowsAfterSendErrorIsReset() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        registerBufferingErrorHandler();
        final IOException failure = new IOException("failure after reset error");
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "reset error");
                    assertFalse(current.isCommitted());
                    current.reset();
                    current.flushBuffer();
                    throw failure;
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        assertSame(failure, assertThrows(IOException.class, () -> processRequest(servlet, httpServletResponse)));
    }

    @Test
    public void testDoProcessRequestRethrowsAfterBufferedSendErrorIsReplaced() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final ServletOutputStream output = mock(ServletOutputStream.class);
        when(httpServletResponse.getOutputStream()).thenReturn(output);
        registerBufferingErrorHandler();
        final IOException failure = new IOException("failure after replaced error");
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "buffered error");
                    assertFalse(current.isCommitted());
                    current.resetBuffer();
                    current.getOutputStream().write('x');
                    current.flushBuffer();
                    assertTrue(current.isCommitted());
                    throw failure;
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        assertSame(failure, assertThrows(IOException.class, () -> processRequest(servlet, httpServletResponse)));
        verify(httpServletResponse).resetBuffer();
        verify(output).write('x');
    }

    @Test
    public void testDoProcessRequestRethrowsAfterNestedSendErrorIsReset() throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        registerBufferingErrorHandler();
        final IOException failure = new IOException("failure after reset nested error");
        final Servlet innerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    current.sendError(503, "reset nested error");
                    assertFalse(current.isCommitted());
                    current.reset();
                    return null;
                })
                .when(innerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));
        final ServletResolver innerResolver = mock(ServletResolver.class);
        when(innerResolver.resolve(any(SlingJakartaHttpServletRequest.class))).thenReturn(innerServlet);
        final Servlet outerServlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final SlingJakartaHttpServletRequest currentRequest = invocation.getArgument(0);
                    final HttpServletResponse currentResponse = invocation.getArgument(1);
                    setField(processor, "servletResolver", innerResolver);
                    processor.processRequest(currentRequest, currentResponse, currentRequest.getResourceResolver());
                    currentResponse.flushBuffer();
                    throw failure;
                })
                .when(outerServlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        assertSame(failure, assertThrows(IOException.class, () -> processRequest(outerServlet, httpServletResponse)));
    }

    @Test
    public void testDoProcessRequestRethrowsWriterAlreadyClosedExceptionWhenResponseIsCommitted() throws Exception {
        final SlingJakartaHttpServletResponseImpl.WriterAlreadyClosedException failure =
                new SlingJakartaHttpServletResponseImpl.WriterAlreadyClosedException();

        assertSame(
                failure,
                assertRethrownWhenCommitted(
                        failure, SlingJakartaHttpServletResponseImpl.WriterAlreadyClosedException.class));
    }

    @Test
    public void testDoProcessRequestDoesNotRethrowWriterAlreadyClosedExceptionWhenResponseIsNotCommitted()
            throws Exception {
        final HttpServletResponse httpServletResponse = mockHttpServletResponse(false);

        processRequestWithFailingServlet(
                new SlingJakartaHttpServletResponseImpl.WriterAlreadyClosedException(), httpServletResponse);

        verify(httpServletResponse, never()).setStatus(anyInt());
    }

    @Test
    public void testDoProcessRequestRethrowsErrorWhenResponseIsCommitted() throws Exception {
        final AssertionError failure = new AssertionError("rendering failed");

        assertSame(failure, assertRethrownWhenCommitted(failure, AssertionError.class));
    }

    @Test
    public void testDoProcessRequestRethrowsCheckedCauseOfSlingExceptionWrapped() throws Exception {
        final Exception cause = new Exception("checked rendering failure");
        final SlingException wrapper = new SlingException("wrapped", cause);

        assertSame(
                cause,
                assertRethrownWhenCommitted(wrapper, SlingException.class).getCause());
    }

    @Test
    public void testProcessRequestRethrowsAndRemovesServiceProcessingMarker() throws Exception {
        assertPublicFailureRestoresMarker(processor::processRequest, null);
    }

    @Test
    public void testProcessRequestRethrowsAndRestoresServiceProcessingMarker() throws Exception {
        assertPublicFailureRestoresMarker(processor::processRequest, "previous");
    }

    @Test
    public void testLegacyProcessRequestRethrowsAndRemovesServiceProcessingMarker() throws Exception {
        assertLegacyFailureRestoresMarker(null);
    }

    @Test
    public void testLegacyProcessRequestRethrowsAndRestoresServiceProcessingMarker() throws Exception {
        assertLegacyFailureRestoresMarker("previous");
    }

    private void assertLegacyFailureRestoresMarker(final String initialMarker) throws Exception {
        final IOException failure = new IOException("failure from legacy public processing");
        final Servlet servlet = mock(Servlet.class);
        doThrow(failure).when(servlet).service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(servlet, createCommittingResponse(), (request, response, resolver) -> {
            final javax.servlet.http.HttpServletRequest legacyRequest =
                    mock(javax.servlet.http.HttpServletRequest.class);
            final javax.servlet.http.HttpServletResponse legacyResponse =
                    mock(javax.servlet.http.HttpServletResponse.class);
            when(legacyRequest.getRequestURI()).thenReturn("/content/test");
            when(legacyRequest.getRequestURL()).thenReturn(new StringBuffer("http://localhost/content/test"));
            when(legacyRequest.getContextPath()).thenReturn("");
            when(legacyRequest.getServletPath()).thenReturn("");
            when(legacyRequest.getMethod()).thenReturn("GET");
            when(legacyRequest.getAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING))
                    .thenReturn(initialMarker);
            when(legacyResponse.isCommitted()).thenReturn(true);
            assertSame(
                    failure,
                    assertThrows(
                            IOException.class,
                            () -> processor.processRequest(legacyRequest, legacyResponse, resolver)));
            verify(legacyRequest).setAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING, Boolean.TRUE);
            if (initialMarker == null) {
                verify(legacyRequest).removeAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING);
            } else {
                verify(legacyRequest).setAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING, initialMarker);
            }
            verify(legacyResponse, never()).reset();
            verify(legacyResponse, never()).setStatus(anyInt());
        });
    }

    private void assertPublicFailureRestoresMarker(final ProcessorEntry entry, final String initialMarker)
            throws Exception {
        final IOException failure = new IOException("failure from public processing");
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final ServletResponse current = invocation.getArgument(1);
                    current.flushBuffer();
                    throw failure;
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(servlet, httpServletResponse, (request, response, resolver) -> {
            when(request.getAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING))
                    .thenReturn(initialMarker);
            assertSame(failure, assertThrows(IOException.class, () -> entry.process(request, response, resolver)));
            verify(request).setAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING, Boolean.TRUE);
            if (initialMarker == null) {
                verify(request).removeAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING);
            } else {
                verify(request).setAttribute(ParameterSupport.MARKER_IS_SERVICE_PROCESSING, initialMarker);
            }
            verify(response, never()).reset();
            verify(response, never()).setStatus(anyInt());
        });
    }

    /**
     * A redirect that completed and committed the response has produced a complete response, so a
     * failure afterwards is not propagated to the caller.
     */
    private void assertCompletedRedirectSuppressesLaterFailure(final RedirectOperation redirect) throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    assertFalse(current.isCommitted());
                    redirect.send(current);
                    assertTrue(current.isCommitted());
                    throw new IOException("failure after successful redirect");
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        processRequest(servlet, httpServletResponse);

        redirect.send(verify(httpServletResponse));
    }

    private void assertRejectedRedirectPropagates(final RedirectOperation redirect) throws Exception {
        final HttpServletResponse httpServletResponse = createCommittingResponse();
        final Servlet servlet = mock(Servlet.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(1);
                    assertFalse(current.isCommitted());
                    current.flushBuffer();
                    assertTrue(current.isCommitted());
                    redirect.send(current);
                    fail("A redirect after flush must be rejected");
                    return null;
                })
                .when(servlet)
                .service(any(ServletRequest.class), any(ServletResponse.class));

        final IllegalStateException thrown =
                assertThrows(IllegalStateException.class, () -> processRequest(servlet, httpServletResponse));

        assertEquals("redirect after commitment", thrown.getMessage());
    }

    private JakartaErrorHandler registerCommittingErrorHandler() throws IOException {
        final JakartaErrorHandler handler = mock(JakartaErrorHandler.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(3);
                    current.setStatus(invocation.getArgument(0));
                    current.flushBuffer();
                    return null;
                })
                .when(handler)
                .handleError(anyInt(), anyString(), anyRequest(), anyResponse());
        processor.setJakartaErrorHandler(handler, null);
        return handler;
    }

    private void registerBufferingErrorHandler() throws IOException {
        final JakartaErrorHandler handler = mock(JakartaErrorHandler.class);
        doAnswer(invocation -> {
                    final HttpServletResponse current = invocation.getArgument(3);
                    current.setStatus(invocation.getArgument(0));
                    return null;
                })
                .when(handler)
                .handleError(anyInt(), anyString(), anyRequest(), anyResponse());
        processor.setJakartaErrorHandler(handler, null);
    }

    /**
     * Captures the output and the commit state instead of passing them to the wrapped response,
     * as a buffering or capturing response wrapper does.
     */
    private static class CapturingResponse extends HttpServletResponseWrapper {

        private boolean committed;

        private int status;

        CapturingResponse(final HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setStatus(final int sc) {
            this.status = sc;
        }

        @Override
        public int getStatus() {
            return this.status;
        }

        @Override
        public void flushBuffer() {
            this.committed = true;
        }

        @Override
        public boolean isCommitted() {
            return this.committed;
        }
    }

    private static HttpServletResponse createCommittingResponse() throws IOException {
        final AtomicBoolean committed = new AtomicBoolean();
        final HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.isCommitted()).thenAnswer(invocation -> committed.get());
        doAnswer(invocation -> {
                    committed.set(true);
                    return null;
                })
                .when(response)
                .flushBuffer();
        doAnswer(invocation -> {
                    if (committed.get()) {
                        throw new IllegalStateException("reset after commitment");
                    }
                    return null;
                })
                .when(response)
                .reset();
        final Answer<Void> redirect = invocation -> {
            if (committed.get()) {
                throw new IllegalStateException("redirect after commitment");
            }
            committed.set(true);
            return null;
        };
        doAnswer(redirect).when(response).sendRedirect(anyString());
        doAnswer(redirect).when(response).sendRedirect(anyString(), anyInt());
        doAnswer(redirect).when(response).sendRedirect(anyString(), anyBoolean());
        doAnswer(redirect).when(response).sendRedirect(anyString(), anyInt(), anyBoolean());
        return response;
    }

    @FunctionalInterface
    private interface RedirectOperation {
        void send(HttpServletResponse response) throws IOException;
    }

    @FunctionalInterface
    private interface ProcessorEntry {
        void process(HttpServletRequest request, HttpServletResponse response, ResourceResolver resolver)
                throws IOException;
    }

    /**
     * Once the response is committed, the error can no longer be reported with a status code or an
     * error page. The exception propagates to the caller; an enclosing servlet container may abort
     * the incomplete response, while direct callers can decide how to handle it.
     */
    private <T extends Throwable> T assertRethrownWhenCommitted(final Throwable failure, final Class<T> expectedType) {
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
        processRequest(servlet, httpServletResponse, processor::doProcessRequest);
    }

    private void processRequest(
            final Servlet servlet, final HttpServletResponse httpServletResponse, final ProcessorEntry entry)
            throws Exception {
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

        entry.process(httpServletRequest, httpServletResponse, resourceResolver);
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
