package com.thoughtcoding.core;

import com.thoughtcoding.observability.Telemetry;
import com.thoughtcoding.security.Sandbox;
import com.thoughtcoding.task.TaskService;
import com.thoughtcoding.tool.tools.SubAgentTool;

/** Owns registration, scheduling and isolated workspaces for the subAgent tool. */
final class SubAgentDispatch implements SubAgentTool.Dispatch {
    private final ThoughtCodingContext context;

    SubAgentDispatch(ThoughtCodingContext context) {
        this.context = context;
    }

    @Override public String submit(String prompt, String description, boolean background, CancelToken token,
                                    TaskService.Run parent, String invocationId) {
        if (parent != null && context.getTaskService() != null) {
            String id = context.getTaskService().createChild(parent, invocationId, prompt, description,
                    background, context.getAppConfig().getAi().isSubagentWorktreeIsolation());
            String session = parent.state().sessionId();
            var runner = new DurableSubAgentRunner(context);
            if (background) {
                context.getSubAgentExecutor().startDurableBackground(id, description,
                        taskToken -> runner.run(id, session, taskToken));
                return "后台子任务已登记: " + id + "，结论将在后续对话注入。";
            }
            return runner.run(id, session, token);
        }

        if (background) {
            // 后台模式：任务用【自己的】token（跨回合存活，不随本回合取消），
            // 由 SubAgentExecutor 统一管理生命周期与结论注入。
            SubAgentExecutor.BackgroundTask task =
                    context.getSubAgentExecutor().startBackground(description,
                            taskToken -> runSubAgent(prompt, description, taskToken, true));
            return "子Agent任务已启动（id: " + task.id() + "，标签: " + description
                            + "），正在后台独立运行。完成后结论会自动注入下一轮对话，无需等待。"
                            + "可继续处理其他任务。";
        }

        // 前台模式：阻塞至子代理得出结论。批内并行由 AgentLoop 通过 SubAgentExecutor 编排。
        String conclusion = runSubAgent(prompt, description, token, false);
        return conclusion == null || conclusion.isBlank() ? "子Agent已结束，但未产出文本结论。" : conclusion;
    }

    private String runSubAgent(String prompt, String description,
                               CancelToken token, boolean background) {
        try (var trace = Telemetry.observation("agent.subagent", "agent", prompt);
             var scope = trace.activate()) {
            trace.metadata("label", description);
            trace.metadata("subagent_id", java.util.UUID.randomUUID().toString());
            trace.metadata("background", background);
            try {
                String result = runSubAgentInternal(prompt, description, token);
                trace.output(result);
                if (token != null && token.isCancelled()) trace.metadata("status", "cancelled");
                return result;
            } catch (RuntimeException error) { trace.error(error); throw error; }
        }
    }

    private String runSubAgentInternal(String prompt, String description,
                                      CancelToken token) {
        if (!context.getAppConfig().getAi().isSubagentWorktreeIsolation()) {
            return new SubAgent(context).run(prompt, description, token);
        }

        WorktreeManager manager = new WorktreeManager(Sandbox.baseWorkspaceRoot());
        WorktreeManager.RunResult result = manager.run(description,
                () -> new SubAgent(context).run(prompt, description, token));
        return result.combinedOutput();
    }
}
