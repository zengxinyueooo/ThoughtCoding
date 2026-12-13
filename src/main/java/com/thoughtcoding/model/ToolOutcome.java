package com.thoughtcoding.model;

import java.util.Objects;

/**
 * 管线结果同时保留是否在 PreToolUse 阶段被阻断，便于不同 UI 做差异化展示。
 */
public record ToolOutcome(ToolResult result, boolean blocked) {
    public ToolOutcome {
        Objects.requireNonNull(result, "result");
    }

    public static ToolOutcome executed(ToolResult result) {
        return new ToolOutcome(result, false);
    }

    public static ToolOutcome blocked(ToolResult result) {
        return new ToolOutcome(result, true);
    }

    public boolean isBlocked() {
        return blocked;
    }

    /** 模型历史中的标准文本：阻断原因保持原文，执行失败统一带“执行失败”前缀。 */
    public String historyText() {
        if (blocked) {
            return result.getError() != null ? result.getError() : "工具执行被阻止。";
        }
        if (result.isSuccess()) {
            return result.getOutput() == null || result.getOutput().isBlank()
                    ? "执行成功（无输出）。" : result.getOutput();
        }
        return "执行失败: " + (result.getError() != null ? result.getError() : "未知错误");
    }
}
