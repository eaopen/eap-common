package org.openea.eap.framework.mq.redis.core.stream;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;

@Slf4j
public class StreamReadPolicy {
    public StreamMessageListenerContainer.ConsumerStreamReadRequest<String> readRequest(String key, String group, String consumer) {
        return StreamMessageListenerContainer.StreamReadRequest
                .builder(StreamOffset.create(key, ReadOffset.lastConsumed()))
                .consumer(Consumer.from(group, consumer))
                .autoAcknowledge(false)
                .cancelOnError(error -> !isRetryable(error))
                .errorHandler(error -> onReadError(key, error))
                .build();
    }

    private boolean isRetryable(Throwable error) {
        // 连接/超时故障可以恢复；配置、权限和反序列化错误仍停止订阅，避免无效循环。
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RedisConnectionFailureException || cause instanceof TransientDataAccessException) {
                return true;
            }
            // Redisson 4.6.1 阻塞读取超时兜底返回 EmptyMap，Spring 适配层却按 List 接收。
            if (cause instanceof ClassCastException && cause.getMessage() != null
                    && cause.getMessage().contains("Collections$EmptyMap")
                    && cause.getMessage().contains("java.util.List")) {
                for (StackTraceElement frame : cause.getStackTrace()) {
                    if ("org.redisson.spring.data.connection.RedissonStreamCommands".equals(frame.getClassName())
                            && "xReadGroup".equals(frame.getMethodName())) {
                        return true;
                    }
                }
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    public void onReadError(String key, Throwable error) {
        if (!isRetryable(error)) {
            log.error("Stream 消费异常，订阅已停止 stream={}", key, error);
            return;
        }
        log.warn("Stream 消费异常，1秒后重试 stream={}", key, error);
        // 固定退避避免 Redis 故障时空转；保留中断信号，使容器能正常停止。
        try {
            Thread.sleep(1000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
