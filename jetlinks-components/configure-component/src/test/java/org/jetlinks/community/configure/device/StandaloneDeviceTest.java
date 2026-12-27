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
package org.jetlinks.community.configure.device;

import org.jetlinks.community.configure.cluster.ClusterConfiguration;
import org.jetlinks.community.configure.cluster.ClusterProperties;
import org.jetlinks.core.device.DeviceInfo;
import org.jetlinks.core.message.codec.DefaultTransport;
import org.jetlinks.core.message.codec.ToDeviceMessageContext;
import org.jetlinks.core.message.property.ReadPropertyMessage;
import org.jetlinks.core.server.session.DeviceSession;
import org.jetlinks.supports.test.InMemoryDeviceRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StandaloneDeviceTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void shouldCountOneSessionAndDeliverOnlyLocalCommands(@TempDir Path directory) {
        var properties = new ClusterProperties();
        var rpc = new ClusterConfiguration().rpcManager(properties);
        var configuration = new DeviceClusterConfiguration();
        var sessions = configuration.deviceSessionManager(rpc);
        sessions.setFilePath(directory.resolve("sessions").toString());
        sessions.setRecordHistory(false);
        sessions.init();
        try {
            var registry = InMemoryDeviceRegistry.create();
            var device = registry.register(DeviceInfo.builder().id("device").build()).block(TIMEOUT);
            var session = mock(DeviceSession.class);
            when(session.getDeviceId()).thenReturn("device");
            when(session.getOperator()).thenReturn(device);
            when(session.getTransport()).thenReturn(DefaultTransport.TCP);
            when(session.isAliveAsync()).thenReturn(Mono.just(true));
            when(session.send(any(ToDeviceMessageContext.class))).thenReturn(Mono.just(true));

            assertSame(session, sessions.compute("device", Mono.just(session), Mono::just).block(TIMEOUT));
            assertEquals(1L, sessions.totalSessions(true).block(TIMEOUT));
            assertEquals(1L, sessions.totalSessions(false).block(TIMEOUT));
            var info = sessions.getSessionInfo().single().block(TIMEOUT);
            assertEquals("device", info.getDeviceId());
            assertEquals(properties.getId(), info.getServerId());

            var broker = configuration.rpcDeviceOperationBroker(rpc, sessions);
            configuration.defaultSendToDeviceMessageHandler(sessions, registry, broker, (op, msg) -> Mono.just(true));
            var command = new ReadPropertyMessage().deviceId("device").messageId("read").addProperties("temperature");
            assertEquals(1, broker.send(properties.getId(), Mono.just(command)).block(TIMEOUT));
            assertEquals(0, broker.send("other-node", Mono.just(command)).block(TIMEOUT));
            var sent = ArgumentCaptor.forClass(ToDeviceMessageContext.class);
            verify(session).send(sent.capture());
            assertSame(command, sent.getValue().getMessage());

            assertEquals(1L, sessions.remove("device", false).block(TIMEOUT));
            assertEquals(0L, sessions.totalSessions(false).block(TIMEOUT));
            assertNull(sessions.getSession("device").block(TIMEOUT));
        } finally {
            sessions.shutdown();
        }
    }
}
