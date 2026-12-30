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
package org.jetlinks.community.iotdb.timeseries;

import org.jetlinks.community.iotdb.IoTDBOperations;
import org.jetlinks.community.iotdb.IoTDBTreeOperations;
import org.jetlinks.community.timeseries.TimeSeriesManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@AutoConfiguration(afterName = "org.jetlinks.community.iotdb.IoTDBConfiguration")
@ConditionalOnExpression("${iotdb.enabled:false} and ${iotdb.time-series.enabled:true}")
public class IoTDBTimeSeriesConfiguration {

    @Bean
    @Primary
    public TimeSeriesManager iotdbTimeSeriesManager(ObjectProvider<IoTDBOperations> tableOperations,
                                                    ObjectProvider<IoTDBTreeOperations> treeOperations) {
        IoTDBTreeOperations tree = treeOperations.getIfAvailable();
        if (tree != null) {
            return new IoTDBTreeTimeSeriesManager(tree);
        }
        IoTDBOperations table = tableOperations.getIfAvailable();
        if (table == null) {
            throw new IllegalStateException("iotdb.enabled is true but no IoTDB client was created");
        }
        return new IoTDBTimeSeriesManager(table);
    }
}
