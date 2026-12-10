package com.hurricache.recipes.support;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * Python-style error taxonomy for recipe code: one class per server status code
 * the recipes actually branch on.
 */
public class HcError extends RuntimeException {

    public final Status.Code code;

    public HcError(Status.Code code, String message) {
        super(message);
        this.code = code;
    }

    public static HcError of(StatusRuntimeException e) {
        Status.Code code = e.getStatus().getCode();
        if (code == Status.Code.NOT_FOUND) {
            return new NotFound(e.getMessage());
        }
        if (code == Status.Code.ALREADY_EXISTS) {
            return new AlreadyExists(e.getMessage());
        }
        if (code == Status.Code.PERMISSION_DENIED) {
            return new PermissionDenied(e.getMessage());
        }
        return new HcError(code, e.getMessage());
    }

    public static class NotFound extends HcError {
        public NotFound(String message) {
            super(Status.Code.NOT_FOUND, message);
        }
    }

    public static class AlreadyExists extends HcError {
        public AlreadyExists(String message) {
            super(Status.Code.ALREADY_EXISTS, message);
        }
    }

    public static class PermissionDenied extends HcError {
        public PermissionDenied(String message) {
            super(Status.Code.PERMISSION_DENIED, message);
        }
    }
}
