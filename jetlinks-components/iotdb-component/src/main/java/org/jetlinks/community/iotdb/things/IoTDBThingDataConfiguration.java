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
package org.jetlinks.community.iotdb.things;

import org.jetlinks.community.iotdb.IoTDBConfiguration;
import org.jetlinks.community.iotdb.IoTDBOperations;
import org.jetlinks.community.iotdb.IoTDBTreeOperations;
import org.jetlinks.community.things.configuration.ThingsConfiguration;
import org.jetlinks.community.things.data.ThingsDataRepositoryStrategy;
import org.jetlinks.core.things.ThingsRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;

// ThingsRegistry comes from ThingsConfiguration, another auto-configuration. It is only injected into the
// strategies, not used as a @ConditionalOnBean condition, so the result does not depend on processing order.
@AutoConfiguration(after = {IoTDBConfiguration.class, ThingsConfiguration.class})
@ConditionalOnClass(ThingsDataRepositoryStrategy.class)
@ConditionalOnExpression("${iotdb.enabled:false} and ${iotdb.things-data.enabled:true}")
public class IoTDBThingDataConfiguration {

    @Bean
    public IoTDBThingDataHelper ioTDBThingDataHelper(ObjectProvider<IoTDBOperations> tableOperations,
                                                     ObjectProvider<IoTDBTreeOperations> treeOperations) {
        IoTDBTreeOperations tree = treeOperations.getIfAvailable();
        if (tree != null) {
            return new IoTDBTreeThingDataHelper(tree);
        }
        IoTDBOperations table = tableOperations.getIfAvailable();
        if (table == null) {
            throw new IllegalStateException("iotdb.enabled is true but no IoTDB client was created");
        }
        return new IoTDBTableThingDataHelper(table);
    }

    @Bean
    public IoTDBRowModeStrategy ioTDBRowModeStrategy(ThingsRegistry registry, IoTDBThingDataHelper helper) {
        return new IoTDBRowModeStrategy(registry, helper);
    }

    @Bean
    public IoTDBColumnModeStrategy ioTDBColumnModeStrategy(ThingsRegistry registry, IoTDBThingDataHelper helper) {
        return new IoTDBColumnModeStrategy(registry, helper);
    }
}
