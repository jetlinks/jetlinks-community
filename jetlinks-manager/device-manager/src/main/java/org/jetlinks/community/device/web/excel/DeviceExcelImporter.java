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
package org.jetlinks.community.device.web.excel;

import lombok.Getter;
import org.hswebframework.ezorm.rdb.mapping.defaults.SaveResult;
import org.hswebframework.web.api.crud.entity.EntityFactoryHolder;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.validator.CreateGroup;
import org.hswebframework.web.validator.ValidatorUtils;
import org.jetlinks.community.device.entity.DeviceProductEntity;
import org.jetlinks.community.device.service.LocalDeviceInstanceService;
import org.jetlinks.community.io.excel.AbstractImporter;
import org.jetlinks.community.io.excel.ImportHelper;
import org.jetlinks.community.io.file.FileManager;
import org.jetlinks.core.metadata.ConfigPropertyMetadata;
import org.jetlinks.core.metadata.PropertyMetadata;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 设备导入.
 *
 * @author zhangji 2023/6/25
 * @since 2.1
 */
public class DeviceExcelImporter extends AbstractImporter<DeviceExcelInfo> {

    @Getter
    private final DeviceProductEntity product;

    private final Map<String, PropertyMetadata> tagMapping = new HashMap<>();

    private final Map<String, ConfigPropertyMetadata> configMapping = new HashMap<>();

    private final Authentication auth;

    private final Function<List<DeviceExcelInfo>, Mono<SaveResult>> saveBatch;

    private final int concurrency;

    private final Map<DeviceExcelInfo, SaveResult> savedBatches = new ConcurrentHashMap<>();

    public DeviceExcelImporter(FileManager fileManager,
                               WebClient client,
                               DeviceProductEntity product,
                               List<ConfigPropertyMetadata> configs,
                               LocalDeviceInstanceService deviceService,
                               Authentication auth) {
        this(fileManager, client, product, configs, auth, null, 1);
    }

    public DeviceExcelImporter(FileManager fileManager,
                               WebClient client,
                               DeviceProductEntity product,
                               List<ConfigPropertyMetadata> configs,
                               Authentication auth,
                               Function<List<DeviceExcelInfo>, Mono<SaveResult>> saveBatch,
                               int concurrency) {
        super(fileManager, client);
        this.product = product;
        this.auth = auth;
        this.saveBatch = saveBatch;
        this.concurrency = concurrency;
        List<PropertyMetadata> tags = product.parseMetadata().getTags();
        for (PropertyMetadata tag : tags) {
            tagMapping.put(tag.getName(), tag);
        }
        for (ConfigPropertyMetadata config : configs) {
            configMapping.put(config.getName(), config);
        }
    }

    @Override
    protected Mono<Void> handleData(Flux<DeviceExcelInfo> data) {
        if (saveBatch == null) {
            return data
                .doOnNext(ValidatorUtils::tryValidate)
                .map(info -> info.initDeviceInstance(product, auth))
                .then();
        }
        return data.collectList()
                   .flatMap(rows -> saveBatch.apply(rows)
                                             .doOnNext(result -> savedBatches.put(rows.get(0), result)))
                   .then();
    }

    public SaveResult takeSaveResult(DeviceExcelInfo firstRow) {
        return savedBatches.remove(firstRow);
    }

    @Override
    protected DeviceExcelInfo newInstance() {
        DeviceExcelInfo deviceExcelInfo = EntityFactoryHolder.newInstance(DeviceExcelInfo.class,DeviceExcelInfo::new);
        deviceExcelInfo.setTagMapping(tagMapping);
        deviceExcelInfo.setConfigMapping(configMapping);
        return deviceExcelInfo;
    }

    @Override
    protected void customImport(ImportHelper<DeviceExcelInfo> helper) {
        if (saveBatch == null) {
            helper.fallbackSingle(true);
        } else {
            helper.bufferSize(100)
                  .concurrency(concurrency)
                  .afterRead(info -> {
                      ValidatorUtils.tryValidate(info, CreateGroup.class);
                      ValidatorUtils.tryValidate(info);
                      info.initDeviceInstance(product, auth);
                  });
        }
        for (PropertyMetadata tag : tagMapping.values()) {
            helper.addHeader(tag.getId(), tag.getName());
        }
        for (ConfigPropertyMetadata config : configMapping.values()) {
            helper.addHeader(config.getProperty(), config.getName());
        }
    }
}
