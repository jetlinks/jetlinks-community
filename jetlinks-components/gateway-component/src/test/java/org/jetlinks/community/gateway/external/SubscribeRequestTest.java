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
package org.jetlinks.community.gateway.external;

import org.hswebframework.web.authorization.Permission;
import org.hswebframework.web.authorization.exception.AccessDenyException;
import org.hswebframework.web.authorization.exception.UnAuthorizedException;
import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.hswebframework.web.authorization.simple.SimplePermission;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;

class SubscribeRequestTest {

    @Test
    void checksCurrentIdentityAndRequestedResourceOnEachSubscription() {
        SubscribeRequest request = new SubscribeRequest();
        var check = request.requirePermission("sample", Permission.ACTION_QUERY);
        StepVerifier.create(check).expectError(UnAuthorizedException.class).verify();

        SimpleAuthentication auth = new SimpleAuthentication();
        auth.setPermissions(List.of(SimplePermission.builder()
            .id("sample").actions(Set.of(Permission.ACTION_QUERY)).build()));
        request.setAuthentication(auth);
        StepVerifier.create(check).expectNext(auth).verifyComplete();
        StepVerifier.create(request.requirePermission("other", Permission.ACTION_QUERY))
            .expectError(AccessDenyException.class).verify();
    }
}
