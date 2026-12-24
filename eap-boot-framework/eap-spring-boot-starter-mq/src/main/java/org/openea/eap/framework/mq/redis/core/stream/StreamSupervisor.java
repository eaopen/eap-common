package org.openea.eap.framework.mq.redis.core.stream;

import java.util.function.BiConsumer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeoutException;

@Slf4j
public class StreamSupervisor implements ApplicationContextAware {
    public record Queue(String key, String group, String consumer, PendingStreamListener listener) {}

    private final StreamMessageListenerContainer<String, MapRecord<String, Object, String>> container;
    private final BiConsumer<String, String> initGroup;
    private final List<Queue> queues;
    private final StreamReadPolicy policy = new StreamReadPolicy();
    private final ScheduledExecutorService monitor;
    private final Phaser inFlight = new Phaser(1);
    private ApplicationContext context;
    private volatile boolean closed;

    @Override
    public void setApplicationContext(ApplicationContext context) {
        this.context = context;
    }

    public StreamSupervisor(StreamMessageListenerContainer<String, MapRecord<String, Object, String>> container,
                     BiConsumer<String, String> initGroup, List<Queue> queues) {
        this.container = container;
        this.initGroup = initGroup;
        this.queues = queues;
        monitor = Executors.newScheduledThreadPool(queues.size(), r -> new Thread(r, "redis-stream-monitor"));
    }

    @EventListener
    public void ready(ApplicationReadyEvent event) {
        if (event.getApplicationContext() == context) start();
    }

    public synchronized void start() {
        if (closed || container.isRunning()) return;
        container.start();
        for (Queue queue : queues) {
            monitor.scheduleWithFixedDelay(new Watch(queue), 0, 2, TimeUnit.HOURS);
        }
    }

    @EventListener
    public void closing(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) stop();
    }

    @PreDestroy
    public void stop() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        monitor.shutdown();
        container.stop();
        try {
            inFlight.awaitAdvanceInterruptibly(inFlight.arriveAndDeregister(), 15, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("Redis 消费关闭等待超时，未确认消息保留在 Pending");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            monitor.shutdownNow();
        }
    }

    private synchronized boolean begin() {
        if (closed) return false;
        inFlight.register();
        return true;
    }

    private void deliver(Queue queue, MapRecord<String, Object, String> record) {
        if (!begin()) return;
        try {
            queue.listener().onMessage(record);
        } catch (Exception error) {
            // 手动确认由业务负责。单条回调失败不应触发读取侧的取消订阅策略。
            log.error("Redis 消息回调异常 stream={}, group={}, id={}", queue.key(), queue.group(), record.getId(), error);
        } finally {
            inFlight.arriveAndDeregister();
        }
    }

    // 每个队列独立串行检查。重新订阅只读新消息，不重放仍在处理或失败的业务。
    final class Watch implements Runnable {
        private final Queue queue;
        private Subscription subscription;
        private boolean scanned;

        Watch(Queue queue) {
            this.queue = queue;
        }

        @Override
        public void run() {
            if (closed) return;
            try {
                if (subscription != null && subscription.isActive()) return;
                if (subscription != null) {
                    container.remove(subscription);
                    subscription = null;
                    log.warn("Redis 订阅停止，重新注册 stream={}", queue.key());
                }
                if (!scanned) {
                    initGroup.accept(queue.key(), queue.group());
                    if (!begin()) return;
                    scanned = true;
                    try {
                        queue.listener().recoverPending();
                    } catch (Exception e) {
                        log.error("Redis Pending 扫描失败 stream={}", queue.key(), e);
                    } finally {
                        inFlight.arriveAndDeregister();
                    }
                }
                synchronized (StreamSupervisor.this) {
                    if (closed) return;
                    subscription = container.register(policy.readRequest(queue.key(), queue.group(), queue.consumer()),
                            record -> deliver(queue, record));
                }
                log.info("Redis 订阅已注册 stream={}", queue.key());
            } catch (Exception e) {
                log.error("Redis 订阅检查失败，2 小时后重试 stream={}", queue.key(), e);
            }
        }
    }
}
