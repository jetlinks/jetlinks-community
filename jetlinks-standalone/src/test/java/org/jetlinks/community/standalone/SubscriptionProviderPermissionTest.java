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
package org.jetlinks.community.standalone;

import org.hswebframework.ezorm.rdb.mapping.ReactiveQuery;
import org.hswebframework.ezorm.rdb.mapping.ReactiveRepository;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.Permission;
import org.hswebframework.web.authorization.ReactiveAuthenticationManager;
import org.hswebframework.web.authorization.define.MergedAuthorizeDefinition;
import org.hswebframework.web.authorization.exception.AccessDenyException;
import org.hswebframework.web.authorization.exception.UnAuthorizedException;
import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.hswebframework.web.authorization.simple.SimplePermission;
import org.hswebframework.web.authorization.simple.SimpleUser;
import org.hswebframework.web.authorization.token.UserToken;
import org.hswebframework.web.authorization.token.UserTokenManager;
import org.jetlinks.community.dashboard.Dashboard;
import org.jetlinks.community.dashboard.DashboardManager;
import org.jetlinks.community.dashboard.DashboardObject;
import org.jetlinks.community.dashboard.Measurement;
import org.jetlinks.community.dashboard.MeasurementDimension;
import org.jetlinks.community.device.entity.DeviceInstanceEntity;
import org.jetlinks.community.device.message.DeviceBatchOperationSubscriptionProvider;
import org.jetlinks.community.device.message.DeviceCurrentStateSubscriptionProvider;
import org.jetlinks.community.device.service.LocalDeviceInstanceService;
import org.jetlinks.community.gateway.external.DefaultMessagingManager;
import org.jetlinks.community.gateway.external.Message;
import org.jetlinks.community.gateway.external.SubscribeRequest;
import org.jetlinks.community.gateway.external.dashboard.DashBoardSubscriptionProvider;
import org.jetlinks.community.gateway.external.socket.WebSocketMessagingHandler;
import org.jetlinks.community.network.NetworkManager;
import org.jetlinks.community.network.manager.debug.DeviceDebugSubscriptionProvider;
import org.jetlinks.community.network.manager.debug.MqttClientDebugSubscriptionProvider;
import org.jetlinks.community.network.manager.debug.MqttServerDebugSubscriptionProvider;
import org.jetlinks.community.network.manager.debug.TcpClientDebugSubscriptionProvider;
import org.jetlinks.community.network.manager.debug.TcpServerDebugSubscriptionProvider;
import org.jetlinks.community.notify.manager.message.NotificationsPublishProvider;
import org.jetlinks.community.rule.engine.messaging.RuleEngineSubscriptionProvider;
import org.jetlinks.core.device.DeviceRegistry;
import org.jetlinks.core.event.EventBus;
import org.jetlinks.core.event.Subscription;
import org.jetlinks.core.trace.TraceHolder;
import org.jetlinks.core.trace.data.SpanDataInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Publisher;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionProviderPermissionTest {

    private final DefaultMessagingManager manager = new DefaultMessagingManager();
    private final EventBus bus = mock(EventBus.class);
    private final NetworkManager networks = mock(NetworkManager.class);
    private final DashboardManager dashboards = mock(DashboardManager.class);
    private final DeviceRegistry registry = mock(DeviceRegistry.class);
    private final LocalDeviceInstanceService batch = mock(LocalDeviceInstanceService.class);
    @SuppressWarnings("unchecked")
    private final ReactiveRepository<DeviceInstanceEntity, String> devices = mock(ReactiveRepository.class);
    private final RuleEngineSubscriptionProvider rules = new RuleEngineSubscriptionProvider(bus);

    @BeforeEach
    void register() {
        manager.register(new DeviceCurrentStateSubscriptionProvider(devices));
        manager.register(new DeviceBatchOperationSubscriptionProvider(batch));
        manager.register(new DeviceDebugSubscriptionProvider(bus, registry));
        manager.register(new DashBoardSubscriptionProvider(dashboards));
        manager.register(rules);
        manager.register(new NotificationsPublishProvider(bus));
        manager.register(new TcpClientDebugSubscriptionProvider(networks));
        manager.register(new TcpServerDebugSubscriptionProvider(networks));
        manager.register(new MqttClientDebugSubscriptionProvider(networks));
        manager.register(new MqttServerDebugSubscriptionProvider(networks));
    }

    @ParameterizedTest
    @CsvSource({
        "/device-current-state, device-instance, query",
        "/debug/device/d/trace, device-instance, query",
        "/device-batch/deploy, device-instance, save",
        "/device-batch/state-sync, device-instance, save",
        "/rule-engine/r/n/event/log, rule-instance, query"
    })
    void rejectsBeforeBusinessAccess(String topic, String resource, String action) {
        assertDenied(topic, resource, action);
    }

    private void assertDenied(String topic, String resource, String action) {
        String other = Permission.ACTION_QUERY.equals(action) ? Permission.ACTION_SAVE : Permission.ACTION_QUERY;
        StepVerifier.create(subscribe(topic, null)).expectError(UnAuthorizedException.class).verify();
        StepVerifier.create(subscribe(topic, auth(null, null))).expectError(AccessDenyException.class).verify();
        StepVerifier.create(subscribe(topic, auth(resource, other))).expectError(AccessDenyException.class).verify();
        StepVerifier.create(subscribe(topic, auth("other", action))).expectError(AccessDenyException.class).verify();
        verifyNoInteractions(bus, networks, dashboards, registry, batch, devices);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/network/tcp/client/n/_send", "/network/tcp/client/n/_subscribe", "/network/tcp/server/n/_subscribe",
        "/network/mqtt/client/n/_publish/string", "/network/mqtt/client/n/_subscribe/string",
        "/network/mqtt/server/n/_subscribe/string"
    })
    void networkDebugRequiresSave(String topic) {
        assertDenied(topic, "network-config", Permission.ACTION_SAVE);
        when(networks.getNetwork(any(), eq("n"))).thenReturn(Mono.never());
        StepVerifier.create(subscribe(topic, auth("network-config", Permission.ACTION_SAVE)))
            .then(() -> verify(networks).getNetwork(any(), eq("n")))
            .thenCancel()
            .verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deviceQueryAllowsStateAndTrace() {
        SimpleAuthentication reader = auth("device-instance", Permission.ACTION_QUERY);
        ReactiveQuery<DeviceInstanceEntity> query = mock(ReactiveQuery.class, RETURNS_SELF);
        when(devices.createQuery()).thenReturn(query);
        when(query.fetch()).thenReturn(Flux.empty());
        StepVerifier.create(subscribe("/device-current-state", reader)).verifyComplete();
        verify(query).fetch();

        when(registry.getDevice("d")).thenReturn(Mono.empty());
        when(bus.publish(anyString(), any(DeviceDebugSubscriptionProvider.TraceOpt.class))).thenReturn(Mono.just(1L));
        when(bus.subscribe(any(Subscription.class), eq(SpanDataInfo.class))).thenReturn(Flux.empty());
        StepVerifier.create(subscribe("/debug/device/d/trace", reader))
            .expectNextCount(TraceHolder.isDisabled() ? 1 : 0)
            .verifyComplete();
        if (!TraceHolder.isDisabled()) {
            verify(registry).getDevice("d");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void deviceSaveAllowsBatchOperations() {
        SimpleAuthentication writer = auth("device-instance", Permission.ACTION_SAVE);
        DeviceInstanceEntity device = new DeviceInstanceEntity();
        device.setId("d");
        when(batch.query(any(QueryParamEntity.class))).thenReturn(Flux.just(device));
        when(batch.deploy(any(Flux.class))).thenReturn(Flux.empty());
        when(batch.syncStateBatch(any(), eq(true))).thenReturn(Flux.empty());
        StepVerifier.create(subscribe("/device-batch/deploy", writer)).verifyComplete();
        StepVerifier.create(subscribe("/device-batch/state-sync", writer)).verifyComplete();
        verify(batch).deploy(any(Flux.class));
        verify(batch).syncStateBatch(any(), eq(true));
    }

    @Test
    void dashboardRequiresLoginBeforeLookup() {
        StepVerifier.create(subscribe("/dashboard/device/d/temperature/current", null))
            .expectError(UnAuthorizedException.class).verify();
        verifyNoInteractions(dashboards);
    }

    @ParameterizedTest
    @CsvSource({"device-instance, result", "dashboard, error"})
    void dashboardDelegatesToMeasurementWithCurrentIdentity(String resource, String expectedType) {
        Dashboard dashboard = mock(Dashboard.class);
        DashboardObject object = mock(DashboardObject.class);
        Measurement measurement = mock(Measurement.class);
        MeasurementDimension dimension = mock(MeasurementDimension.class);
        when(dashboards.getDashboard("device")).thenReturn(Mono.just(dashboard));
        when(dashboard.getObject("d")).thenReturn(Mono.just(object));
        when(object.getMeasurement("temperature")).thenReturn(Mono.just(measurement));
        when(measurement.getDimension("current")).thenReturn(Mono.just(dimension));
        when(dimension.getValue(any())).thenAnswer(invocation -> Mono.deferContextual(context -> {
            Authentication current = context.get(Authentication.class);
            return current.hasPermission("device-instance", Permission.ACTION_QUERY)
                ? Mono.just(22)
                : Mono.error(new AccessDenyException());
        }));

        UserTokenManager tokens = mock(UserTokenManager.class);
        UserToken token = mock(UserToken.class);
        ReactiveAuthenticationManager identities = mock(ReactiveAuthenticationManager.class);
        when(tokens.getByToken("test")).thenReturn(Mono.just(token));
        when(token.getUserId()).thenReturn("operator");
        when(identities.getByUserId("operator")).thenReturn(Mono.just(auth(resource, Permission.ACTION_QUERY)));
        WebSocketSession session = mock(WebSocketSession.class, RETURNS_DEEP_STUBS);
        when(session.getHandshakeInfo().getUri()).thenReturn(URI.create("ws://localhost/messaging/test"));
        WebSocketMessage frame = mock(WebSocketMessage.class);
        when(frame.getType()).thenReturn(WebSocketMessage.Type.TEXT);
        when(frame.getPayloadAsText()).thenReturn("""
            {"id":"test","type":"sub","topic":"/dashboard/device/d/temperature/current"}
            """);
        when(session.receive()).thenReturn(Flux.just(frame));
        when(session.textMessage(anyString())).thenReturn(frame);
        when(session.send(any())).thenAnswer(call -> Flux.from(call.<Publisher<WebSocketMessage>>getArgument(0)).then());
        when(session.close(any())).thenReturn(Mono.empty());

        StepVerifier.create(new WebSocketMessagingHandler(manager, tokens, identities).handle(session)).verifyComplete();
        verify(dimension).getValue(any());
        verify(session).textMessage(contains("\"type\":\"" + expectedType + "\""));
    }

    @Test
    void ruleInstanceRegistersAndAcceptsOnlyQuery() {
        MergedAuthorizeDefinition definitions = new MergedAuthorizeDefinition();
        rules.custom(definitions);
        assertEquals(1, definitions.getResources().size());
        var definition = definitions.getResources().iterator().next();
        assertEquals("rule-instance", definition.getId());
        assertEquals(Set.of(Permission.ACTION_QUERY), definition.getActionIds());
        when(bus.subscribe(any(Subscription.class))).thenReturn(Flux.empty());
        StepVerifier.create(subscribe("/rule-engine/r/n/event/log", auth(definition.getId(), Permission.ACTION_QUERY)))
            .verifyComplete();
        verify(bus).subscribe(any(Subscription.class));
    }

    @Test
    void notificationsUseOnlyTheCurrentUser() {
        StepVerifier.create(subscribe("/notifications", null)).expectError(UnAuthorizedException.class).verify();
        StepVerifier.create(subscribe("/notifications", new SimpleAuthentication()))
            .expectError(UnAuthorizedException.class).verify();
        verifyNoInteractions(bus);

        when(bus.subscribe(any(Subscription.class))).thenReturn(Flux.empty());
        StepVerifier.create(subscribe("/notifications", auth(null, null))).verifyComplete();
        ArgumentCaptor<Subscription> capture = ArgumentCaptor.forClass(Subscription.class);
        verify(bus).subscribe(capture.capture());
        assertArrayEquals(new String[]{"/notifications/user/operator/*/*"}, capture.getValue().getTopics());
    }

    private Flux<Message> subscribe(String topic, SimpleAuthentication auth) {
        return manager.subscribe(SubscribeRequest.builder()
            .id("test").topic(topic).authentication(auth)
            .parameter(Map.of("deviceId", List.of("d"), "request", "test", "userId", "other"))
            .build());
    }

    private static SimpleAuthentication auth(String resource, String action) {
        SimpleAuthentication auth = new SimpleAuthentication();
        auth.setUser(SimpleUser.builder().id("operator").build());
        auth.setPermissions(resource == null ? List.of() : List.of(SimplePermission.builder()
            .id(resource).actions(Set.of(action)).build()));
        return auth;
    }
}
