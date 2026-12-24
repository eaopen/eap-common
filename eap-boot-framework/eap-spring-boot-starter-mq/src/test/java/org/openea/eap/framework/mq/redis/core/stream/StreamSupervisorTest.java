package org.openea.eap.framework.mq.redis.core.stream;

import java.util.function.BiConsumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

import java.util.List;

import static org.mockito.Mockito.*;

public class StreamSupervisorTest {
    @Test
    public void failedCallbackDoesNotCancelSubscriptionOrReplay() throws Exception {
        var container = mock(StreamMessageListenerContainer.class);
        var listener = mock(PendingStreamListener.class);
        var queue = new StreamSupervisor.Queue("key", "group", "consumer", listener);
        var supervisor = new StreamSupervisor(container, (key, group) -> {}, List.of(queue));
        try {
            supervisor.new Watch(queue).run();
            var callback = ArgumentCaptor.forClass(StreamListener.class);
            verify(container).register(any(), callback.capture());
            var bad = mock(MapRecord.class);
            var next = mock(MapRecord.class);
            doThrow(new IllegalStateException("business failure")).when(listener).onMessage(bad);
            callback.getValue().onMessage(bad);
            callback.getValue().onMessage(next);
            verify(listener).onMessage(bad);
            verify(listener).onMessage(next);
            verify(listener).recoverPending();
        } finally {
            supervisor.stop();
        }
    }

    @Test
    public void stoppedSubscriptionIsReplacedOnceWithoutReplayingPending() throws Exception {
        StreamMessageListenerContainer<String, MapRecord<String, Object, String>> container =
                mock(StreamMessageListenerContainer.class);
        var listener = mock(PendingStreamListener.class);
        var queue = new StreamSupervisor.Queue("key", "group", "consumer", listener);
        BiConsumer<String, String> redis = mock(BiConsumer.class);
        var supervisor = new StreamSupervisor(container, redis, List.of(queue));
        var watch = supervisor.new Watch(queue);
        var first = mock(Subscription.class);
        var second = mock(Subscription.class);
        when(first.isActive()).thenReturn(true, false);
        when(second.isActive()).thenReturn(true);
        when(container.register(any(), any())).thenReturn(first)
                .thenThrow(new IllegalStateException("transient registration failure")).thenReturn(second);
        verifyNoInteractions(container, redis, listener);
        watch.run();
        watch.run();
        verify(container).register(any(), any());
        watch.run();
        watch.run();
        watch.run();
        verify(container).remove(first);
        verify(listener).recoverPending();
        verify(container, times(3)).register(any(), any());
        supervisor.stop();
        watch.run();
        verify(second).isActive();
    }

    @Test
    public void readyIsIdempotentAndFailureDoesNotBlockOtherQueues() throws Exception {
        var container = mock(StreamMessageListenerContainer.class);
        when(container.isRunning()).thenReturn(false, true);
        BiConsumer<String, String> redis = mock(BiConsumer.class);
        var listener = mock(PendingStreamListener.class);
        var queues = java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> new StreamSupervisor.Queue("q" + i, "g", "c", listener)).toList();
        var supervisor = new StreamSupervisor(container, redis, queues);
        doThrow(new IllegalStateException("offline")).when(redis).accept("q0", "g");
        try {
            var context = mock(ConfigurableApplicationContext.class);
            supervisor.setApplicationContext(context);
            var ready = mock(ApplicationReadyEvent.class);
            supervisor.ready(ready);
            verifyNoInteractions(redis, listener);
            when(ready.getApplicationContext()).thenReturn(context);
            supervisor.ready(ready);
            supervisor.ready(ready);
            supervisor.closing(new ContextClosedEvent(mock(ConfigurableApplicationContext.class)));
            verify(container, never()).stop();
            verify(container, timeout(5000).times(5)).register(any(), any());
            verify(listener, times(5)).recoverPending();
            verify(container).start();
        } finally {
            supervisor.stop();
        }
    }
}
