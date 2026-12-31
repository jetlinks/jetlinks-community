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
package org.jetlinks.community.device.message;

import org.hswebframework.ezorm.rdb.mapping.ReactiveRepository;
import org.hswebframework.web.authorization.Permission;
import org.hswebframework.web.authorization.exception.AccessDenyException;
import org.hswebframework.web.authorization.exception.UnAuthorizedException;
import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.hswebframework.web.authorization.simple.SimplePermission;
import org.hswebframework.web.authorization.simple.SimpleUser;
import org.jetlinks.community.device.DeviceManagerConstants;
import org.jetlinks.community.device.entity.DeviceInstanceEntity;
import org.jetlinks.community.gateway.external.DefaultMessagingManager;
import org.jetlinks.community.gateway.external.Message;
import org.jetlinks.community.gateway.external.SubscribeRequest;
import org.jetlinks.core.device.DeviceMessageSender;
import org.jetlinks.core.device.DeviceOperator;
import org.jetlinks.core.device.DeviceRegistry;
import org.jetlinks.core.event.EventBus;
import org.jetlinks.core.event.Subscription;
import org.jetlinks.core.event.TopicPayload;
import org.jetlinks.core.message.property.ReadPropertyMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.*;

class DeviceMessageSubscriptionPermissionTest {
    private static final String READ = "/device/p/d/message/property/report";
    private static final String SEND = "/device-message-sender/p/d";
    private final DefaultMessagingManager manager = new DefaultMessagingManager();
    private final EventBus bus = mock(EventBus.class);
    private final DeviceRegistry registry = mock(DeviceRegistry.class);
    @SuppressWarnings("unchecked")
    private final ReactiveRepository<DeviceInstanceEntity, String> devices = mock(ReactiveRepository.class);

    @BeforeEach
    void register() {
        manager.register(new DeviceMessageSubscriptionProvider(bus));
        manager.register(new DeviceMessageSendSubscriptionProvider(registry, devices));
    }

    @ParameterizedTest
    @ValueSource(strings = {READ, SEND, "/device-message-sender/p/*"})
    void rejectsBeforeAccessingDevices(String topic) {
        StepVerifier.create(subscribe(topic, null)).expectError(UnAuthorizedException.class).verify();
        StepVerifier.create(subscribe(topic, auth(null))).expectError(AccessDenyException.class).verify();
        String other = READ.equals(topic) ? Permission.ACTION_SAVE : Permission.ACTION_QUERY;
        StepVerifier.create(subscribe(topic, auth(other))).expectError(AccessDenyException.class).verify();
        verifyNoInteractions(bus, registry, devices);
    }

    @Test
    void queryAllowsSubscription() {
        when(bus.subscribe(any(Subscription.class))).thenReturn(Flux.just(TopicPayload.of(READ, "sample")));
        StepVerifier.create(subscribe(READ, auth(Permission.ACTION_QUERY)).map(Message::getPayload))
            .expectNext("sample").verifyComplete();
    }

    @Test
    @SuppressWarnings("unchecked")
    void saveAllowsSending() {
        DeviceOperator device = mock(DeviceOperator.class);
        DeviceMessageSender sender = mock(DeviceMessageSender.class);
        var reply = new ReadPropertyMessage().newReply();
        when(registry.getDevice("d")).thenReturn(Mono.just(device));
        when(device.messageSender()).thenReturn(sender);
        when(sender.send(any(Mono.class))).thenReturn(Flux.just(reply));
        StepVerifier.create(subscribe(SEND, auth(Permission.ACTION_SAVE)).map(Message::getPayload))
            .expectNext(reply).verifyComplete();
    }

    private Flux<Message> subscribe(String topic, SimpleAuthentication auth) {
        return manager.subscribe(SubscribeRequest.builder().id("request").topic(topic).authentication(auth)
            .parameter(new ReadPropertyMessage().addProperties("temperature").toJson()).build());
    }

    private static SimpleAuthentication auth(String action) {
        SimpleAuthentication auth = new SimpleAuthentication();
        auth.setUser(SimpleUser.builder().id("operator").build());
        auth.setPermissions(action == null ? List.of() : List.of(SimplePermission.builder()
            .id(DeviceManagerConstants.Resources.device).actions(Set.of(action)).build()));
        return auth;
    }
}
