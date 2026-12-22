package dev.tapri.dispatch.common;

public class AppException extends RuntimeException {
    public final int status;
    public final String code;
    public final Object details;

    public AppException(int status, String code, String message, Object details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public AppException(int status, String code, String message) {
        this(status, code, message, null);
    }
}
