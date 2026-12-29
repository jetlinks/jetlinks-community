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
package org.jetlinks.community.device.web;

import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.hswebframework.ezorm.rdb.mapping.ReactiveRepository;
import org.hswebframework.ezorm.rdb.mapping.defaults.SaveResult;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.User;
import org.jetlinks.community.device.entity.DeviceInstanceEntity;
import org.jetlinks.community.device.entity.DeviceProductEntity;
import org.jetlinks.community.device.entity.DeviceTagEntity;
import org.jetlinks.community.device.service.DeviceConfigMetadataManager;
import org.jetlinks.community.device.service.LocalDeviceInstanceService;
import org.jetlinks.community.device.service.LocalDeviceProductService;
import org.jetlinks.community.device.web.response.ImportDeviceInstanceResult;
import org.jetlinks.community.io.file.FileInfo;
import org.jetlinks.community.io.file.FileManager;
import org.jetlinks.community.io.file.FileOption;
import org.jetlinks.core.device.DeviceProductOperator;
import org.jetlinks.core.device.DeviceRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeviceImportLogTest {

    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detailFileMatchesTheSaveResult(boolean saveFails) throws Exception {
        var service = mock(LocalDeviceInstanceService.class);
        var productService = mock(LocalDeviceProductService.class);
        var registry = mock(DeviceRegistry.class);
        var operator = mock(DeviceProductOperator.class);
        var metadata = mock(DeviceConfigMetadataManager.class);
        var transaction = mock(TransactionalOperator.class);
        var fileManager = mock(FileManager.class);
        var tagRepository = (ReactiveRepository<DeviceTagEntity, String>) mock(ReactiveRepository.class);
        var product = new DeviceProductEntity();
        product.setId("probe-product");
        product.setName("Probe Product");

        when(productService.findById("probe-product")).thenReturn(Mono.just(product));
        when(registry.getProduct("probe-product")).thenReturn(Mono.just(operator));
        when(operator.getMetadata()).thenReturn(Mono.just(product.parseMetadata()));
        when(metadata.getDeviceConfigMetadataByProductId("probe-product")).thenReturn(Flux.empty());
        when(service.save(org.mockito.ArgumentMatchers.<Publisher<DeviceInstanceEntity>>any()))
            .thenAnswer(call -> Flux.<DeviceInstanceEntity>from(call.getArgument(0))
                                    .single()
                                    .flatMap(device -> saveFails
                                        ? Mono.error(new IllegalStateException("probe persistence failure"))
                                        : Mono.just(SaveResult.of(1, 0))));
        when(tagRepository.save(org.mockito.ArgumentMatchers.<Publisher<DeviceTagEntity>>any()))
            .thenReturn(Mono.just(SaveResult.of(0, 0)));
        when(transaction.transactional(org.mockito.ArgumentMatchers.<Mono<Tuple2<SaveResult, SaveResult>>>any()))
            .thenAnswer(call -> call.getArgument(0));

        AtomicReference<byte[]> detailBytes = new AtomicReference<>();
        when(fileManager.saveFile(anyString(), any(), eq(FileOption.tempFile))).thenAnswer(call -> {
            Flux<DataBuffer> data = call.getArgument(1);
            return DataBufferUtils.join(data).map(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                DataBufferUtils.release(buffer);
                detailBytes.set(bytes);
                FileInfo detail = new FileInfo();
                detail.setAccessUrl("https://example.invalid/import-detail.xlsx");
                return detail;
            });
        });

        WebClient.Builder client = WebClient.builder().exchangeFunction(request ->
            Mono.just(ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "application/json")
                .body("[{\"id\":\"probe-device\",\"name\":\"Probe Device\"},{\"id\":\"invalid-device\"}]")
                .build()));
        DeviceInstanceController controller = new DeviceInstanceController(service, registry, productService,
            null, tagRepository, null, metadata, null, transaction, fileManager, client, null, null, null);
        Authentication auth = mock(Authentication.class);
        User user = mock(User.class);
        when(auth.getUser()).thenReturn(user);
        when(user.getId()).thenReturn("probe-user");
        when(user.getName()).thenReturn("Probe User");

        List<ImportDeviceInstanceResult> response;
        try (var authStatic = mockStatic(Authentication.class)) {
            authStatic.when(Authentication::currentReactive).thenReturn(Mono.just(auth));
            response = controller.doBatchImportByProductWithLog("probe-product", false,
                "https://example.invalid/devices.json", 1).collectList().block(Duration.ofSeconds(15));
        }

        assertNotNull(response);
        assertEquals(1, response.stream().filter(row -> row.getDetailFile() != null).count());
        assertEquals(saveFails ? 0 : 1, response.stream().filter(row -> row.getResult() != null).count());
        assertEquals(saveFails ? 1 : 0, response.stream().filter(row -> row.getMessage() != null
            && row.getMessage().contains("probe persistence failure")).count());
        verify(service).save(org.mockito.ArgumentMatchers.<Publisher<DeviceInstanceEntity>>any());

        assertNotNull(detailBytes.get());
        List<String> cells = new ArrayList<>();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(detailBytes.get()))) {
            workbook.getSheetAt(0).forEach(row -> row.forEach(cell -> cells.add(cell.toString())));
        }
        if (saveFails) {
            assertTrue(cells.stream().anyMatch(cell -> cell.contains("probe persistence failure")), cells::toString);
            assertFalse(cells.contains("成功"), cells::toString);
        } else {
            assertEquals(1, cells.stream().filter("成功"::equals).count(), cells::toString);
        }
    }
}
