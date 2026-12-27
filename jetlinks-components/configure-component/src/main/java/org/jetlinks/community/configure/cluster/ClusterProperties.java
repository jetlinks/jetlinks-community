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

import lombok.Getter;
import lombok.Setter;
import org.jetlinks.core.trace.TraceHolder;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Collections;

@ConfigurationProperties(prefix = "jetlinks.cluster")
@Getter
@Setter
public class ClusterProperties {

    private static String NAME = "default";

    private String id = "default";

    private String name = NAME;

    public void setId(String id) {
        this.id = id;
        Cluster.setup(id, id, Collections.emptyMap());
        TraceHolder.setupGlobalName(id);
    }

    public void setName(String name) {
        this.name = name;
        NAME = name;
    }

    public static String globalName() {
        return NAME;
    }


}
