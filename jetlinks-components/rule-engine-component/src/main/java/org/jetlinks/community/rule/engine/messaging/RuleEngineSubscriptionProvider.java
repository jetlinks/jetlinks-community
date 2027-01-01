/*
 * Copyright 2025 JetLinks https://www.jetlinks.cn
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
package org.jetlinks.community.rule.engine.messaging;

import org.hswebframework.web.authorization.Permission;
import org.hswebframework.web.authorization.define.AuthorizeDefinitionContext;
import org.hswebframework.web.authorization.define.AuthorizeDefinitionCustomizer;
import org.hswebframework.web.authorization.define.ResourceDefinition;
import org.jetlinks.community.gateway.external.Message;
import org.jetlinks.community.gateway.external.SubscribeRequest;
import org.jetlinks.community.gateway.external.SubscriptionProvider;
import org.jetlinks.core.event.EventBus;
import org.jetlinks.core.event.Subscription;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;


@Component
public class RuleEngineSubscriptionProvider implements SubscriptionProvider, AuthorizeDefinitionCustomizer {

    private static final String RESOURCE = "rule-instance";
    private final EventBus eventBus;

    public RuleEngineSubscriptionProvider(EventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public String id() {
        return "rule-engine";
    }

    @Override
    public String name() {
        return "规则引擎";
    }

    @Override
    public String[] getTopicPattern() {
        return new String[]{"/rule-engine/**"};
    }

    @Override
    public void custom(AuthorizeDefinitionContext context) {
        context.addResource(ResourceDefinition.of(RESOURCE, "规则引擎-实例")
                                              .addAction(Permission.ACTION_QUERY, "查询"));
    }

    @Override
    public Flux<Message> subscribe(SubscribeRequest request) {
        return request
            .requirePermission(RESOURCE, Permission.ACTION_QUERY)
            .flatMapMany(auth -> eventBus.subscribe(Subscription.of(
                request.getId(), request.getTopic(), Subscription.Feature.local, Subscription.Feature.broker)))
            .map(msg -> Message.success(request.getId(), msg.getTopic(), msg.decode()));
    }
}
