package org.openea.eap.framework.mq.redis.core.stream;

import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.stream.StreamListener;

public interface PendingStreamListener extends StreamListener<String, MapRecord<String, Object, ?>> {
    void recoverPending() throws Exception;
}
