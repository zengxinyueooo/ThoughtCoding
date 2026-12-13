package com.thoughtcoding.model;

/**
 * 封装工具执行结果
 */
public class ToolResult {
    public enum Failure { NONE, ERROR, TIMEOUT, INTERRUPTED, CANCELLED, TRANSPORT }
    private final Failure failure;
    private final boolean success;
    private final String output;
    private final String error;
    private final long executionTime;

    public ToolResult(boolean success, String output, String error, long executionTime) {
        this(success, output, error, executionTime, success ? Failure.NONE : Failure.ERROR);
    }

    private ToolResult(boolean success, String output, String error, long executionTime, Failure failure) {
        this.failure = failure;
        this.success = success;
        this.output = output;
        this.error = error;
        this.executionTime = executionTime;
    }

    public static ToolResult success(String output, long executionTime) {
        return new ToolResult(true, output, null, executionTime);
    }

    public static ToolResult error(String error, long executionTime) {
        return new ToolResult(false, null, error, executionTime);
    }

    public static ToolResult uncertain(Failure cause, String error, long elapsed) {
        if (cause == null || cause == Failure.NONE || cause == Failure.ERROR)
            throw new IllegalArgumentException("Missing interruption or transport failure");
        return new ToolResult(false, null, error, elapsed, cause);
    }

    public Failure failure() { return failure; }
    public boolean isUncertain() { return failure != Failure.NONE && failure != Failure.ERROR; }

    // Getters
    public boolean isSuccess() { return success; }
    public String getOutput() { return output; }
    public String getError() { return error; }
    public long getExecutionTime() { return executionTime; }

    @Override
    public String toString() {
        if (success) {
            return String.format("Success: %s (%dms)", output, executionTime);
        } else {
            return String.format("Error: %s (%dms)", error, executionTime);
        }
    }
}