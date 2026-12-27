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
package org.jetlinks.community.rule.engine.configuration;

import org.jetlinks.community.configure.cluster.ClusterConfiguration;
import org.jetlinks.community.configure.cluster.ClusterProperties;
import org.jetlinks.core.rpc.RpcManager;
import org.jetlinks.rule.engine.api.RuleData;
import org.jetlinks.rule.engine.api.scheduler.ScheduleJob;
import org.jetlinks.rule.engine.api.scheduler.Scheduler;
import org.jetlinks.rule.engine.api.task.ExecutableTaskExecutor;
import org.jetlinks.rule.engine.api.task.Task;
import org.jetlinks.rule.engine.api.task.TaskExecutorProvider;
import org.jetlinks.rule.engine.api.worker.Worker;
import org.jetlinks.rule.engine.cluster.scheduler.SchedulerRpcService;
import org.jetlinks.rule.engine.condition.DefaultConditionEvaluator;
import org.jetlinks.rule.engine.defaults.LocalWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StandaloneSchedulerTest {

    @Test
    void shouldScheduleAndExecuteOnceOnLocalWorker() {
        var cluster = new ClusterConfiguration();
        RpcManager rpc = cluster.rpcManager(new ClusterProperties());
        var configuration = new RuleEngineConfiguration();
        var properties = new RuleEngineProperties();

        var executor = mock(ExecutableTaskExecutor.class);
        var provider = mock(TaskExecutorProvider.class);
        when(provider.getExecutor()).thenReturn("test");
        when(provider.createTask(any())).thenReturn(Mono.just(executor));
        var input = RuleData.create("payload");
        when(executor.execute(input)).thenReturn(Mono.empty());

        var worker = new LocalWorker("worker", "worker", cluster.eventBus(), new DefaultConditionEvaluator());
        worker.addExecutor(provider);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("worker", worker);
        var scheduler = configuration.ruleScheduler(properties, beans.getBeanProvider(Worker.class));
        beans.registerSingleton("scheduler", scheduler);
        var registry = configuration.schedulerRegistry(rpc, beans.getBeanProvider(Scheduler.class), properties);

        var job = new ScheduleJob();
        job.setInstanceId("instance");
        job.setRuleId("rule");
        job.setNodeId("node");
        job.setName("test");
        job.setExecutor("test");
        var timeout = Duration.ofSeconds(5);
        try {
            assertFalse(rpc.getServices(SchedulerRpcService.class).hasElements().block(timeout));
            assertEquals(scheduler.getId(), rpc.getService(rpc.currentServerId(), scheduler.getId(), SchedulerRpcService.class)
                                               .flatMap(SchedulerRpcService::getId)
                                               .block(timeout));
            assertSame(scheduler, registry.getSchedulers().single().block(timeout));
            Task task = scheduler.schedule(job).single().block(timeout);
            assertNotNull(task);
            assertEquals(worker.getId(), task.getWorkerId());
            scheduler.getTask(task.getId()).flatMap(found -> found.execute(input)).block(timeout);
            verify(executor).execute(input);
            scheduler.shutdown(job.getInstanceId()).block(timeout);
            assertEquals(0L, scheduler.totalTask().block(timeout));
        } finally {
            scheduler.dispose();
        }
    }
}
