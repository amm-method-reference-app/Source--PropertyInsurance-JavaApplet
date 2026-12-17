package com.pinsure.server.web;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.ServletConfig;
import javax.servlet.ServletContext;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Minimal stand-ins for the servlet container (dynamic proxies, so there is no servlet implementation on the test
 * class path). A method the code under test calls that the stub does not know throws, so a new dependency on the
 * container shows up as a failing test instead of a silent default.
 */
final class ServletStubs {
    private ServletStubs() {
    }

    /** A servlet context with attributes and init parameters held in maps. */
    static final class Context {
        final Map<String, Object> attributes = new LinkedHashMap<String, Object>();
        final Map<String, String> initParams = new LinkedHashMap<String, String>();
        final ServletContext proxy;

        Context() {
            proxy = (ServletContext) Proxy.newProxyInstance(Context.class.getClassLoader(),
                    new Class<?>[] {ServletContext.class}, new InvocationHandler() {
                        public Object invoke(Object self, Method m, Object[] a) {
                            String n = m.getName();
                            if ("getAttribute".equals(n)) {
                                return attributes.get(a[0]);
                            }
                            if ("setAttribute".equals(n)) {
                                attributes.put((String) a[0], a[1]);
                                return null;
                            }
                            if ("removeAttribute".equals(n)) {
                                attributes.remove(a[0]);
                                return null;
                            }
                            if ("getInitParameter".equals(n)) {
                                return initParams.get(a[0]);
                            }
                            return object(self, m, a);
                        }
                    });
        }
    }

    /** One request/response pair: what the test sends and what the servlet wrote. */
    static final class Exchange {
        String method = "POST";
        String pathInfo;
        byte[] body = new byte[0];
        InputStream bodyStream;
        final Map<String, String> requestHeaders = new LinkedHashMap<String, String>();

        int status = -1;
        String contentType;
        String characterEncoding;
        int contentLength = -1;
        final Map<String, String> responseHeaders = new LinkedHashMap<String, String>();
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        int outputStreamRequests;

        Exchange header(String name, String value) {
            requestHeaders.put(name.toLowerCase(), value);
            return this;
        }

        Exchange body(String text) {
            try {
                body = text.getBytes("UTF-8");
            } catch (java.io.UnsupportedEncodingException ex) {
                throw new IllegalStateException(ex);
            }
            return this;
        }

        String responseHeader(String name) {
            return responseHeaders.get(name.toLowerCase());
        }

        String responseText() {
            try {
                return new String(written.toByteArray(), "UTF-8");
            } catch (java.io.UnsupportedEncodingException ex) {
                throw new IllegalStateException(ex);
            }
        }

        HttpServletRequest request() {
            return (HttpServletRequest) Proxy.newProxyInstance(Exchange.class.getClassLoader(),
                    new Class<?>[] {HttpServletRequest.class}, new InvocationHandler() {
                        public Object invoke(Object self, Method m, Object[] a) throws Throwable {
                            String n = m.getName();
                            if ("getMethod".equals(n)) {
                                return method;
                            }
                            if ("getPathInfo".equals(n)) {
                                return pathInfo;
                            }
                            if ("getHeader".equals(n)) {
                                return requestHeaders.get(((String) a[0]).toLowerCase());
                            }
                            if ("getInputStream".equals(n)) {
                                final InputStream in = bodyStream != null ? bodyStream
                                        : new ByteArrayInputStream(body);
                                return new ServletInputStream() {
                                    @Override
                                    public int read() throws IOException {
                                        return in.read();
                                    }

                                    @Override
                                    public int read(byte[] b, int off, int len) throws IOException {
                                        return in.read(b, off, len);
                                    }
                                };
                            }
                            return object(self, m, a);
                        }
                    });
        }

        HttpServletResponse response() {
            return (HttpServletResponse) Proxy.newProxyInstance(Exchange.class.getClassLoader(),
                    new Class<?>[] {HttpServletResponse.class}, new InvocationHandler() {
                        public Object invoke(Object self, Method m, Object[] a) throws Throwable {
                            String n = m.getName();
                            if ("setStatus".equals(n)) {
                                status = ((Integer) a[0]).intValue();
                                return null;
                            }
                            if ("setContentType".equals(n)) {
                                contentType = (String) a[0];
                                return null;
                            }
                            if ("setCharacterEncoding".equals(n)) {
                                characterEncoding = (String) a[0];
                                return null;
                            }
                            if ("setContentLength".equals(n)) {
                                contentLength = ((Integer) a[0]).intValue();
                                return null;
                            }
                            if ("setHeader".equals(n)) {
                                responseHeaders.put(((String) a[0]).toLowerCase(), (String) a[1]);
                                return null;
                            }
                            if ("getOutputStream".equals(n)) {
                                outputStreamRequests++;
                                return new ServletOutputStream() {
                                    @Override
                                    public void write(int b) {
                                        written.write(b);
                                    }

                                    @Override
                                    public void write(byte[] b, int off, int len) {
                                        written.write(b, off, len);
                                    }
                                };
                            }
                            return object(self, m, a);
                        }
                    });
        }
    }

    /** A servlet config whose context is the given one. */
    static ServletConfig config(final ServletContext context) {
        return (ServletConfig) Proxy.newProxyInstance(ServletStubs.class.getClassLoader(),
                new Class<?>[] {ServletConfig.class}, new InvocationHandler() {
                    public Object invoke(Object self, Method m, Object[] a) {
                        String n = m.getName();
                        if ("getServletContext".equals(n)) {
                            return context;
                        }
                        if ("getServletName".equals(n)) {
                            return "api";
                        }
                        if ("getInitParameter".equals(n)) {
                            return null;
                        }
                        if ("getInitParameterNames".equals(n)) {
                            return Collections.enumeration(Collections.emptyList());
                        }
                        return object(self, m, a);
                    }
                });
    }

    private static Object object(Object self, Method m, Object[] a) {
        String n = m.getName();
        if ("toString".equals(n)) {
            return "stub";
        }
        if ("hashCode".equals(n)) {
            return Integer.valueOf(System.identityHashCode(self));
        }
        if ("equals".equals(n)) {
            return Boolean.valueOf(self == a[0]);
        }
        throw new UnsupportedOperationException("the stub does not implement " + n);
    }
}
