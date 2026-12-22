/*
 * Copyright 2026 JetLinks https://www.jetlinks.cn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jetlinks.community.network.mqtt.client;

import io.vertx.core.Vertx;
import io.vertx.mqtt.MqttClient;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttServer;
import org.jetlinks.core.message.codec.MqttMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class VertxMqttClientShutdownTest {

    @Test
    void closesConnectionWhileWaitingForConnack() throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            CompletableFuture<MqttEndpoint> handshake = new CompletableFuture<>();
            CompletableFuture<Void> disconnected = new CompletableFuture<>();
            MqttServer broker = MqttServer.create(vertx);
            broker.endpointHandler(endpoint -> {
                endpoint.closeHandler(ignored -> disconnected.complete(null));
                handshake.complete(endpoint);
            });
            broker.listen(0, "127.0.0.1")
                  .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            MqttClientProperties properties = new MqttClientProperties();
            properties.setId("shutdown-test");
            properties.setClientId("shutdown-test");
            properties.setRemoteHost("127.0.0.1");
            properties.setRemotePort(broker.actualPort());
            MqttClientProvider provider = new MqttClientProvider(null, vertx, new MockEnvironment());
            VertxMqttClient client = (VertxMqttClient) provider.createNetwork(properties)
                                                            .block(Duration.ofSeconds(5));

            handshake.get(5, TimeUnit.SECONDS);
            assertNotNull(client);
            assertTrue(client.isLoading());
            assertFalse(client.isAlive());

            CompletableFuture<Void> publish = client.publish(mock(MqttMessage.class)).toFuture();
            assertFalse(publish.isDone());

            client.shutdown();

            assertNull(client.getClient());
            ExecutionException error = assertThrows(ExecutionException.class, () -> publish.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause() instanceof IllegalStateException);
            disconnected.get(5, TimeUnit.SECONDS);
            assertFalse(client.isAlive());
            assertFalse(client.isLoading());
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void ignoresCompletionFromReplacedClient() {
        VertxMqttClient client = new VertxMqttClient("replacement-test");
        MqttClient first = mock(MqttClient.class, RETURNS_SELF);
        MqttClient replacement = mock(MqttClient.class, RETURNS_SELF);

        client.setClient(first, true);
        client.setClient(replacement, true);

        verify(first).disconnect();
        assertFalse(client.setLoading(false, first));
        assertSame(replacement, client.getClient());
        assertTrue(client.isLoading());

        assertTrue(client.setLoading(false, replacement));
        assertFalse(client.isLoading());
        client.shutdown();
        verify(replacement).disconnect();
    }
}
