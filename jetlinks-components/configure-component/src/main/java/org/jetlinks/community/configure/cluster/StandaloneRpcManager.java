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
package org.jetlinks.community.configure.cluster;

import lombok.RequiredArgsConstructor;
import org.jetlinks.core.rpc.LocalRpcManager;
import org.jetlinks.core.rpc.RpcService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RequiredArgsConstructor
final class StandaloneRpcManager extends LocalRpcManager {

    private final String serverId;

    @Override
    public String currentServerId() {
        return serverId;
    }

    // 集群调用方会单独合并本机结果，服务发现只能列出其他节点。
    @Override
    public <I> Flux<RpcService<I>> getServices(Class<I> service) {
        return Flux.empty();
    }

    @Override
    public <I> Flux<RpcService<I>> getServices(String serviceId, Class<I> service) {
        return Flux.empty();
    }

    @Override
    public Flux<RpcService<?>> getServices() {
        return Flux.empty();
    }

    @Override
    public <I> Mono<I> getService(String serverNodeId, Class<I> service) {
        return serverId.equals(serverNodeId) ? super.getService(serverNodeId, service) : Mono.empty();
    }

    @Override
    public <I> Mono<I> getService(String serverNodeId, String serviceId, Class<I> service) {
        return serverId.equals(serverNodeId)
            ? super.getServices(serviceId, service).next().map(RpcService::service)
            : Mono.empty();
    }
}
