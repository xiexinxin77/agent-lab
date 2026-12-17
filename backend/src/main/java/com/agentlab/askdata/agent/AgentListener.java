package com.agentlab.askdata.agent;

@FunctionalInterface
public interface AgentListener {
    void onEvent(AgentEvent event);
}
