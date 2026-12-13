package com.thoughtcoding.model;

/** Read-only cancellation capability shared by model, process and tracing adapters. */
public interface Cancellation {
    boolean isCancelled();
    void check();
    void onCancel(Runnable action);
}
