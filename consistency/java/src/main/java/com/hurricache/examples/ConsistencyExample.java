package com.hurricache.examples;

import com.google.protobuf.ByteString;
import com.hurricache.grpc.BinaryPayload;
import com.hurricache.grpc.CreateRequest;
import com.hurricache.grpc.GetRequest;
import com.hurricache.grpc.HurriCacheGrpcServiceGrpc;
import com.hurricache.grpc.HurriCacheGrpcServiceGrpc.HurriCacheGrpcServiceBlockingStub;
import com.hurricache.grpc.Key;
import com.hurricache.grpc.KeyBinaryPayload;
import com.hurricache.grpc.UpdateRequest;
import com.hurricache.grpc.Value;
import com.hurricache.grpc.ValueType;
import com.hurricache.utils.ClientSendTimeInterceptor;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class ConsistencyExample {
    private static final long REQUEST_TIMEOUT_SECONDS = 5;
    private static final Duration DATA_TTL = Duration.ofMinutes(5);

    private ConsistencyExample() {}

    public static void main(String[] args) throws InterruptedException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        ByteString keyBytes = ByteString.copyFromUtf8("consistency-example:" + UUID.randomUUID());
        Key key = Key.newBuilder()
                .setPayload(KeyBinaryPayload.newBuilder().setPayload(keyBytes).setSize(keyBytes.size()))
                .build();

        System.out.printf("Connecting to %s:%d%n", host, port);
        var channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
        try {
            var stub = HurriCacheGrpcServiceGrpc.newBlockingStub(channel);
            long createdAt = System.currentTimeMillis();
            long expiresAt = createdAt + DATA_TTL.toMillis();

            var create = CreateRequest.newBuilder().setKey(key).setValue(intValue(10, expiresAt)).build();
            atTimestamp(stub, createdAt).createKeyValue(create);
            System.out.println("Created value: 10");

            var delayedUpdate = UpdateRequest.newBuilder().setKey(key).setValue(intValue(15, expiresAt)).build();
            long delayedTimestamp = System.currentTimeMillis();
            Thread.sleep(1_000);
            long newerTimestamp = System.currentTimeMillis();
            if (newerTimestamp <= delayedTimestamp) {
                throw new IllegalStateException("The clock must advance between update timestamps");
            }
            var newerUpdate = UpdateRequest.newBuilder().setKey(key).setValue(intValue(20, expiresAt)).build();
            atTimestamp(stub, newerTimestamp).updateValue(newerUpdate);
            System.out.println("Newer update accepted: 20");

            try {
                atTimestamp(stub, delayedTimestamp).updateValue(delayedUpdate);
                throw new IllegalStateException("The delayed update unexpectedly succeeded");
            } catch (StatusRuntimeException error) {
                if (error.getStatus().getCode() != Status.Code.ABORTED) {
                    throw error;
                }
                System.out.println("Delayed update to 15: ABORTED");
            }

            var read = GetRequest.newBuilder().setKey(key).build();
            var response = atTimestamp(stub, System.currentTimeMillis()).getValue(read);
            var value = response.getValueUnordered().getValue();
            if (!response.hasValueUnordered() || !value.hasIntPayload() || value.getIntPayload() != 20) {
                throw new IllegalStateException("Expected the newer int64 value 20 after the rejected write");
            }
            System.out.printf("Final value: %d%n", value.getIntPayload());
        } finally {
            channel.shutdownNow();
        }
    }

    private static Value intValue(long value, long expiresAt) {
        return Value.newBuilder()
                .setValueType(ValueType.INT)
                .setValue(BinaryPayload.newBuilder().setIntPayload(value))
                .setTtl(expiresAt)
                .build();
    }

    private static HurriCacheGrpcServiceBlockingStub atTimestamp(HurriCacheGrpcServiceBlockingStub stub,
                                                                 long timestamp) {
        Metadata headers = new Metadata();
        headers.put(ClientSendTimeInterceptor.CLIENT_TS_KEY, timestamp);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
}
