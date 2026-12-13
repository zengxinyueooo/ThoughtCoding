package com.thoughtcoding.execution;

import com.thoughtcoding.model.Cancellation;
import java.nio.file.Path;

public interface CommandExecutor {
    Result execute(String command, Path workspace, int timeoutSeconds, Cancellation token) throws Exception;

    record Result(int exitCode, String output, boolean truncated) {}
}
