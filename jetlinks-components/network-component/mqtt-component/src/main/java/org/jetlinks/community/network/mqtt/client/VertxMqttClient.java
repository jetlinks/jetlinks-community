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
package org.jetlinks.community.network.mqtt.client;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.netty.util.ReferenceCountUtil;
import io.vertx.core.buffer.Buffer;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.jetlinks.community.network.DefaultNetworkType;
import org.jetlinks.community.network.NetworkType;
import org.jetlinks.core.message.codec.MqttMessage;
import org.jetlinks.core.message.codec.SimpleMqttMessage;
import org.jetlinks.core.topic.Topic;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple3;
import reactor.util.function.Tuples;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 使用Vertx，MQTT Client。
 *
 * @author zhouhao
 * @since 1.0
 */
@Slf4j
public class VertxMqttClient implements MqttClient {

    @Getter
    private volatile io.vertx.mqtt.MqttClient client;

    private final Topic<Tuple3<String, FluxSink<MqttMessage>, Integer>> subscriber = Topic.createRoot();

    private final String id;

    private volatile boolean loading;

    private final List<Consumer<io.vertx.mqtt.MqttClient>> loadListeners = new ArrayList<>();

    //订阅前缀
    @Setter
    private String topicPrefix;

    public void setLoading(boolean loading) {
        setLoading(loading, null);
    }

    boolean setLoading(boolean loading, io.vertx.mqtt.MqttClient expectedClient) {
        io.vertx.mqtt.MqttClient current;
        List<Consumer<io.vertx.mqtt.MqttClient>> listeners;
        synchronized (this) {
            current = client;
            if (expectedClient != null && current != expectedClient) {
                return false;
            }
            this.loading = loading;
            if (loading) {
                return true;
            }
            listeners = drainLoadListeners();
        }
        listeners.forEach(listener -> listener.accept(current));
        return true;
    }

    private List<Consumer<io.vertx.mqtt.MqttClient>> drainLoadListeners() {
        List<Consumer<io.vertx.mqtt.MqttClient>> listeners = new ArrayList<>(loadListeners);
        loadListeners.clear();
        return listeners;
    }

    public boolean isLoading() {
        return loading;
    }

    public VertxMqttClient(String id) {
        this.id = id;
    }

    public void setClient(io.vertx.mqtt.MqttClient client) {
        setClient(client, false);
    }

    void setClient(io.vertx.mqtt.MqttClient client, boolean connecting) {
        client
            .closeHandler(nil -> log.debug("mqtt client [{}] closed", id))
            .publishHandler(msg -> {
                if (this.client != client) {
                    return;
                }
                try {
                    MqttMessage mqttMessage = SimpleMqttMessage
                        .builder()
                        .messageId(msg.messageId())
                        .topic(msg.topicName())
                        .payload(msg.payload().getByteBuf())
                        .dup(msg.isDup())
                        .retain(msg.isRetain())
                        .qosLevel(msg.qosLevel().value())
                        .properties(msg.properties())
                        .build();
                    log.debug("handle mqtt message \n{}", mqttMessage);
                    subscriber
                        .findTopic(msg.topicName().replace("#", "**").replace("+", "*"))
                        .flatMapIterable(Topic::getSubscribers)
                        .subscribe(sink -> {
                            try {
                                sink.getT2().next(mqttMessage);
                            } catch (Exception e) {
                                log.error("handle mqtt message error", e);
                            }
                        });
                } catch (Throwable e) {
                    log.error("handle mqtt message error", e);
                }
            });
        io.vertx.mqtt.MqttClient previous;
        boolean reSubscribeNow;
        synchronized (this) {
            previous = this.client;
            this.client = client;
            if (connecting) {
                loading = true;
            }
            reSubscribeNow = !loading;
            if (loading) {
                loadListeners.add(current -> {
                    if (current == client) {
                        reSubscribe(client);
                    }
                });
            }
        }
        if (previous != client) {
            disconnect(previous);
        }
        if (reSubscribeNow && client.isConnected()) {
            reSubscribe(client);
        }
    }

    private void reSubscribe(io.vertx.mqtt.MqttClient client) {
        subscriber
            .getAllSubscriber()
            .filter(topic -> !topic.getSubscribers().isEmpty())
            .collectMap(topic -> getCompleteTopic(convertMqttTopic(topic.getSubscribers().iterator().next().getT1())),
                        topic -> topic.getSubscribers().iterator().next().getT3())
            .filter(MapUtils::isNotEmpty)
            .subscribe(topics -> {
                log.debug("subscribe mqtt topic {}", topics);
                client.subscribe(topics);
            });
    }

    private String convertMqttTopic(String topic) {
        return topic.replace("**", "#").replace("*", "+");
    }

    protected String parseTopic(String topic) {
        //适配emqx共享订阅
        if (topic.startsWith("$share")) {
            topic = Stream.of(topic.split("/"))
                          .skip(2)
                          .collect(Collectors.joining("/", "/", ""));
        } else if (topic.startsWith("$queue")) {
            topic = topic.substring(6);
        }
        if (topic.startsWith("//")) {
            return topic.substring(1);
        }
        return topic;
    }

    //获取完整的topic
    protected String getCompleteTopic(String topic) {
        if (StringUtils.isEmpty(topicPrefix)) {
            return topic;
        }
        return topicPrefix.concat(topic);
    }

    @Override
    public Flux<MqttMessage> subscribe(List<String> topics, int qos) {
        return Flux.create(sink -> {

            Disposable.Composite composite = Disposables.composite();

            for (String topic : topics) {
                String realTopic = parseTopic(topic);
                String completeTopic = getCompleteTopic(topic);

                Topic<Tuple3<String, FluxSink<MqttMessage>, Integer>> sinkTopic = subscriber
                    .append(realTopic
                                .replace("#", "**")
                                .replace("+", "*"));

                Tuple3<String, FluxSink<MqttMessage>, Integer> topicQos = Tuples.of(topic, sink, qos);

                boolean first = sinkTopic.getSubscribers().isEmpty();
                sinkTopic.subscribe(topicQos);
                composite.add(() -> {
                    io.vertx.mqtt.MqttClient current = client;
                    if (!sinkTopic.unsubscribe(topicQos).isEmpty()
                        && current != null && current.isConnected() && sinkTopic.getSubscribers().isEmpty()) {
                        current.unsubscribe(convertMqttTopic(completeTopic), result -> {
                            if (result.succeeded()) {
                                log.debug("unsubscribe mqtt topic {}", completeTopic);
                            } else {
                                log.debug("unsubscribe mqtt topic {} error", completeTopic, result.cause());
                            }
                        });
                    }
                });

                //首次订阅
                io.vertx.mqtt.MqttClient current = client;
                if (first && current != null && current.isConnected()) {
                    log.debug("subscribe mqtt topic {}", completeTopic);
                    current.subscribe(convertMqttTopic(completeTopic), qos, result -> {
                        if (!result.succeeded()) {
                            sink.error(result.cause());
                        }
                    });
                }
            }

            sink.onDispose(composite);

        });
    }

    private Mono<Void> doPublish(io.vertx.mqtt.MqttClient client, MqttMessage message) {
        if (client == null) {
            return Mono.error(new IllegalStateException("MQTT client is not connected"));
        }
        return Mono.create((sink) -> {
            ByteBuf payload = message.getPayload();
            Buffer buffer = Buffer.buffer(payload);
            client.publish(message.getTopic(),
                           buffer,
                           MqttQoS.valueOf(message.getQosLevel()),
                           message.isDup(),
                           message.isRetain(),
                           result -> {
                               try {
                                   if (result.succeeded()) {
                                       log.info("publish mqtt [{}] message success: {}", client.clientId(), message);
                                       sink.success();
                                   } else {
                                       log.info("publish mqtt [{}] message error : {}", client.clientId(), message, result.cause());
                                       sink.error(result.cause());
                                   }
                               } finally {
                                   ReferenceCountUtil.safeRelease(payload);
                               }
                           });
        });
    }

    @Override
    public Mono<Void> publish(MqttMessage message) {
        return Mono.create(sink -> {
            io.vertx.mqtt.MqttClient current;
            synchronized (this) {
                if (loading) {
                    loadListeners.add(client -> doPublish(client, message)
                        .subscribe(sink::success, sink::error, sink::success));
                    return;
                }
                current = client;
            }
            doPublish(current, message).subscribe(sink::success, sink::error, sink::success);
        });
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public NetworkType getType() {
        return DefaultNetworkType.MQTT_CLIENT;
    }

    @Override
    public void shutdown() {
        io.vertx.mqtt.MqttClient current;
        List<Consumer<io.vertx.mqtt.MqttClient>> listeners;
        synchronized (this) {
            current = client;
            client = null;
            loading = false;
            listeners = drainLoadListeners();
        }
        disconnect(current);
        listeners.forEach(listener -> listener.accept(null));
    }

    void disconnect(io.vertx.mqtt.MqttClient client) {
        if (client != null) {
            try {
                client.disconnect();
            } catch (Exception e) {
                log.warn("disconnect mqtt client [{}] error", id, e);
            }
        }
    }

    @Override
    public boolean isAlive() {
        io.vertx.mqtt.MqttClient current = client;
        return current != null && current.isConnected();
    }

    @Override
    public boolean isAutoReload() {
        return true;
    }

}
