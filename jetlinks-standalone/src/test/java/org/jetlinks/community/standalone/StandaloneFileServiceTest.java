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

import org.jetlinks.community.configure.cluster.ClusterConfiguration;
import org.jetlinks.community.configure.cluster.ClusterProperties;
import org.jetlinks.community.io.file.FileInfo;
import org.jetlinks.community.io.file.FileProperties;
import org.jetlinks.community.io.file.service.LocalFileServiceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class StandaloneFileServiceTest {

    @Test
    void shouldStoreReadAndDeleteOnCurrentNode(@TempDir Path directory) {
        var rpc = new ClusterConfiguration().rpcManager(new ClusterProperties());
        var properties = new FileProperties();
        properties.setStorageBasePath(directory.toString());
        var files = new LocalFileServiceProvider(rpc, properties, mock(ReactiveRedisTemplate.class));
        var info = new FileInfo();
        info.setPath("local.txt");
        var timeout = Duration.ofSeconds(5);
        var data = DefaultDataBufferFactory.sharedInstance.wrap("local".getBytes(UTF_8));
        var saved = files.saveFile(info.getPath(), Flux.just(data)).block(timeout);
        assertEquals(5L, saved.getLength());

        var service = rpc.getService(rpc.currentServerId(), LocalFileServiceProvider.Service.class).block(timeout);
        assertTrue(service.existFile(info.getPath()).block(timeout));
        var read = DataBufferUtils.join(files.read(info, ignored -> Mono.empty())).block(timeout);
        try {
            assertEquals("local", read.toString(UTF_8));
        } finally {
            DataBufferUtils.release(read);
        }

        assertTrue(service.delete(info.getPath()).block(timeout));
        assertFalse(Files.exists(directory.resolve(info.getPath())));
    }
}
