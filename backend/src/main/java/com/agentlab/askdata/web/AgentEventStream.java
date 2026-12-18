package com.agentlab.askdata.web;

import com.agentlab.askdata.agent.AgentEvent;
import com.agentlab.askdata.agent.AgentListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/**
 * 一次 /api/chat 请求对应的 SSE 通道：SseEmitter 的创建、推送、结束、超时、断开全在这里。
 *
 * <pre>
 *   ChatController            AgentEventStream                   浏览器
 *   ──────────────            ────────────────                   ──────
 *   new AgentEventStream() →  创建 SseEmitter，注册回调
 *   return getEmitter()    →  Spring 保持 HTTP 连接不关闭
 *   (后台线程) agent.chat(.., stream)
 *        DataAgent 每产生一个事件 → onEvent() → emitter.send()  →  data: {"type":"step",...}
 *   finally complete()     →  emitter.complete()                 →  连接正常结束
 *
 *   浏览器关页面 / 网络断开  →  send 抛异常，标记 closed，之后的事件直接丢弃
 *   超过 timeout            →  推一条 error，然后结束
 * </pre>
 *
 * 它实现了 {@link AgentListener}，所以 DataAgent 完全不知道 SSE 的存在，只管 onEvent。
 */
class AgentEventStream implements AgentListener {

    private static final Logger log = LoggerFactory.getLogger(AgentEventStream.class);

    private final SseEmitter emitter;
    /** 连接已经结束（正常完成、超时、或前端断开），之后不再推送 */
    private volatile boolean closed;

    AgentEventStream(long timeoutMillis) {
        this.emitter = new SseEmitter(timeoutMillis);
        // 这三个回调由 Spring 在连接结束时触发（不在我们的后台线程里）
        emitter.onCompletion(() -> closed = true);
        emitter.onError(e -> closed = true);
        emitter.onTimeout(() -> {
            onEvent(AgentEvent.error("处理超时（超过 " + timeoutMillis / 1000 + " 秒），请稍后重试或换个问法"));
            complete();
        });
    }

    /** 交给 Spring MVC 作为 Controller 的返回值 */
    SseEmitter getEmitter() {
        return emitter;
    }

    /** 推一条事件给前端：一条 SSE，data 是事件的 JSON */
    @Override
    public void onEvent(AgentEvent event) {
        if (closed) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().data(event.toPayload(), MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // 前端已经断开（关了页面、刷新）；Agent 会继续跑完，但事件不再发送
            closed = true;
            log.debug("SSE client disconnected, dropping events from now on: {}", e.getMessage());
        }
    }

    /** 正常结束这次推送；重复调用无副作用 */
    void complete() {
        if (closed) {
            return;
        }
        closed = true;
        emitter.complete();
    }
}
