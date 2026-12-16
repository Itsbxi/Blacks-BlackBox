/*
 * Adapted from libxposed/service (Apache License 2.0):
 * https://github.com/libxposed/service
 * Record converted to a plain class for minSdk desugaring safety;
 * accessor signatures (status()/message()) match upstream.
 */
package io.github.libxposed.service;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Objects;

/**
 * Result of an asynchronous hot reload request.
 */
public final class HotReloadResult {
    /** The completion status. */
    public enum Status {
        SUCCEEDED,
        FAILED,
        UNSUPPORTED,
        IN_PROGRESS,
        PROCESS_DIED
    }

    private final Status status;
    private final String message;

    public HotReloadResult(@NonNull Status status, @Nullable String message) {
        this.status = Objects.requireNonNull(status);
        this.message = message;
    }

    @NonNull
    public Status status() {
        return status;
    }

    @Nullable
    public String message() {
        return message;
    }

    static HotReloadResult from(int code, @Nullable String message) {
        Status status;
        switch (code) {
            case IXposedService.HOT_RELOAD_SUCCEEDED:
                status = Status.SUCCEEDED;
                break;
            case IXposedService.HOT_RELOAD_FAILED:
                status = Status.FAILED;
                break;
            case IXposedService.HOT_RELOAD_UNSUPPORTED:
                status = Status.UNSUPPORTED;
                break;
            case IXposedService.HOT_RELOAD_IN_PROGRESS:
                status = Status.IN_PROGRESS;
                break;
            case IXposedService.HOT_RELOAD_PROCESS_DIED:
                status = Status.PROCESS_DIED;
                break;
            default:
                throw new XposedService.ServiceException(
                        "Invalid hot reload status code: " + code);
        }
        return new HotReloadResult(status, message);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HotReloadResult)) return false;
        HotReloadResult other = (HotReloadResult) o;
        return status == other.status && Objects.equals(message, other.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(status, message);
    }

    @Override
    public String toString() {
        return "HotReloadResult[status=" + status + ", message=" + message + "]";
    }
}
