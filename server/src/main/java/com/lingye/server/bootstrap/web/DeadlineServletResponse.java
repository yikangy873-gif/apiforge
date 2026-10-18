package com.lingye.server.bootstrap.web;

import com.lingye.server.http.ResponseIoGuard;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;

/** Covers converter output and direct servlet output, including the final container-buffer flush. */
final class DeadlineServletResponse extends HttpServletResponseWrapper {
    private final ResponseIoGuard.Scope scope;
    private ServletOutputStream stream;
    private PrintWriter writer;
    DeadlineServletResponse(HttpServletResponse response, ResponseIoGuard.Scope scope) { super(response); this.scope = scope; }
    private void before() throws IOException { scope.armWrite(); scope.check(); }
    @Override public ServletOutputStream getOutputStream() throws IOException {
        if (writer != null) throw new IllegalStateException("getWriter() already called");
        if (stream == null) {
            ServletOutputStream delegate = super.getOutputStream();
            stream = new ServletOutputStream() {
                @Override public boolean isReady() { return delegate.isReady(); }
                @Override public void setWriteListener(WriteListener listener) { delegate.setWriteListener(listener); }
                @Override public void write(int value) throws IOException { before(); delegate.write(value); scope.check(); }
                @Override public void write(byte[] bytes, int offset, int length) throws IOException { before(); delegate.write(bytes, offset, length); scope.check(); }
                @Override public void flush() throws IOException { before(); delegate.flush(); scope.check(); }
                @Override public void close() throws IOException { before(); delegate.close(); scope.check(); }
            };
        }
        return stream;
    }
    @Override public PrintWriter getWriter() throws IOException {
        if (stream != null) throw new IllegalStateException("getOutputStream() already called");
        if (writer == null) {
            PrintWriter delegate = super.getWriter();
            writer = new PrintWriter(new Writer() {
                @Override public void write(char[] text, int offset, int length) throws IOException { before(); delegate.write(text, offset, length); scope.check(); }
                @Override public void flush() throws IOException { before(); delegate.flush(); scope.check(); }
                @Override public void close() throws IOException { before(); delegate.close(); scope.check(); }
            });
        }
        return writer;
    }
    @Override public void flushBuffer() throws IOException { before(); super.flushBuffer(); scope.check(); }
    void finish() throws IOException {
        before();
        if (writer != null) writer.close(); else getOutputStream().close();
        scope.check();
    }
    @Override public void sendError(int status) throws IOException { before(); super.sendError(status); scope.check(); }
    @Override public void sendError(int status, String message) throws IOException { before(); super.sendError(status, message); scope.check(); }
    @Override public void sendRedirect(String location) throws IOException { before(); super.sendRedirect(location); scope.check(); }
}
