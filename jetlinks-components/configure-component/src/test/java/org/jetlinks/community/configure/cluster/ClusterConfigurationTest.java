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

import org.jetlinks.core.rpc.RpcManager;
import org.jetlinks.supports.cluster.redis.RedisClusterManager;
import org.jetlinks.supports.event.InternalEventBus;
import org.jetlinks.supports.scalecube.ExtendedCluster;
import org.jetlinks.supports.scalecube.rpc.ScalecubeRpcManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

class ClusterConfigurationTest {

    // 按需创建 Bean，验证装配时无需连接 Redis 或启动网络传输。
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withInitializer(context -> context.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()))
        .withUserConfiguration(ClusterConfiguration.class);

    @Test
    void shouldUseLocalRpcByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RpcManager.class)
                               .hasSingleBean(InternalEventBus.class)
                               .hasSingleBean(RedisClusterManager.class)
                               .doesNotHaveBean(ExtendedCluster.class)
                               .doesNotHaveBean(ScalecubeRpcManager.class);
            var rpc = context.getBean(RpcManager.class);
            assertThat(rpc).isInstanceOf(StandaloneRpcManager.class);
            assertThat(rpc.currentServerId()).isEqualTo("default");
        });
    }

    @Test
    void shouldIgnoreLegacyNetworkSettings() {
        runner.withPropertyValues("jetlinks.cluster.seeds[0]=127.0.0.1:12345",
                                  "jetlinks.cluster.port=12345",
                                  "jetlinks.cluster.rpc-port=12346")
              .run(context -> {
                  assertThat(context).doesNotHaveBean(ExtendedCluster.class)
                                     .doesNotHaveBean(ScalecubeRpcManager.class);
                  assertThat(context.getBean("rpcManager")).isInstanceOf(StandaloneRpcManager.class);
              });
    }

    @Test
    void shouldKeepLocalRegistrationsOutOfRemoteDiscovery() {
        var rpc = new StandaloneRpcManager("node-1");
        Runnable service = () -> {};
        var registration = rpc.registerService("task", service);

        assertThat(rpc.currentServerId()).isEqualTo("node-1");
        StepVerifier.create(rpc.getServices()).verifyComplete();
        StepVerifier.create(rpc.getServices(Runnable.class)).verifyComplete();
        StepVerifier.create(rpc.getServices("task", Runnable.class)).verifyComplete();
        StepVerifier.create(rpc.getService("node-2", "task", Runnable.class)).verifyComplete();
        StepVerifier.create(rpc.getService("node-1", "task", Runnable.class)).expectNext(service).verifyComplete();

        registration.dispose();
        StepVerifier.create(rpc.getService("node-1", "task", Runnable.class)).verifyComplete();
    }
}
