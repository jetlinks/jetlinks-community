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

import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.exception.AccessDenyException;
import org.hswebframework.web.authorization.exception.UnAuthorizedException;
import org.jetlinks.community.device.DeviceManagerConstants;
import org.jetlinks.community.gateway.external.SubscribeRequest;
import reactor.core.publisher.Mono;

import java.util.Set;

final class DeviceSubscriptionPermissions {

    private DeviceSubscriptionPermissions() {
    }

    static Mono<Authentication> requirePermission(SubscribeRequest request, String action) {
        String resource = DeviceManagerConstants.Resources.device;
        return Mono.fromSupplier(request::getAuthentication)
                   .switchIfEmpty(Mono.error(UnAuthorizedException::new))
                   .filter(auth -> auth.hasPermission(resource, action))
                   .switchIfEmpty(Mono.error(() -> new AccessDenyException.NoStackTrace(resource, Set.of(action))));
    }
}
