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
package org.jetlinks.community.gateway.external;

import lombok.*;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.exception.AccessDenyException;
import org.hswebframework.web.authorization.exception.UnAuthorizedException;
import org.jetlinks.community.ValueObject;
import org.jetlinks.community.gateway.external.socket.MessagingRequest;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Set;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SubscribeRequest implements ValueObject {

    private String id;

    private String topic;

    private Map<String, Object> parameter;

    private Authentication authentication;

    @Override
    public Map<String, Object> values() {
        return parameter;
    }

    /** 在订阅时获取请求身份，缺少身份时以 {@link UnAuthorizedException} 终止。 */
    public Mono<Authentication> requireAuthentication() {
        return Mono.fromSupplier(this::getAuthentication)
                   .switchIfEmpty(Mono.error(UnAuthorizedException::new));
    }

    /**
     * 在订阅时校验业务指定的资源和动作，仅在授权通过后返回当前请求身份。
     * 身份缺失或权限不足时分别以 {@link UnAuthorizedException} 或 {@link AccessDenyException} 终止。
     */
    public Mono<Authentication> requirePermission(String resource, String action) {
        return requireAuthentication()
            .filter(auth -> auth.hasPermission(resource, action))
            .switchIfEmpty(Mono.error(() -> new AccessDenyException.NoStackTrace(resource, Set.of(action))));
    }

    public static SubscribeRequest of(MessagingRequest request,
                                      Authentication authentication) {
        return SubscribeRequest.builder()
            .id(request.getId())
            .topic(request.getTopic())
            .parameter(request.getParameter())
            .authentication(authentication)
            .build();

    }
}
