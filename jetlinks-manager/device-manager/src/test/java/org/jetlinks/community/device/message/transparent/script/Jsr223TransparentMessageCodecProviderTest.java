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
package org.jetlinks.community.device.message.transparent.script;

import org.jetlinks.core.message.property.ReadPropertyMessage;
import org.jetlinks.core.message.property.ReportPropertyMessage;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Jsr223TransparentMessageCodecProviderTest {

    @Test
    void shouldEncodeWithRegisteredCallbackAndDecodeWithBoundFunction() {
        String script = """
            codec.onDownstream(function (context) { context.setPayload('ok'); });
            function decode(context) { return {value: context.text()}; }
            """;
        ReadPropertyMessage request = new ReadPropertyMessage();
        request.setDeviceId("sensor-1");

        new Jsr223TransparentMessageCodecProvider()
            .createCodec(Map.of("script", script))
            .flatMapMany(codec -> codec.encode(request).flatMapMany(codec::decode))
            .cast(ReportPropertyMessage.class)
            .as(StepVerifier::create)
            .assertNext(report -> {
                assertEquals("sensor-1", report.getDeviceId());
                assertEquals(Map.of("value", "ok"), report.getProperties());
            })
            .verifyComplete();
    }
}
