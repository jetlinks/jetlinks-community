# 网关模块

统一管理设备网关服务,消息网关.

## 消息订阅权限

`SubscriptionProvider` 在建立订阅时按业务权限校验当前请求身份。使用 `SubscribeRequest.requirePermission(resource, action)` 时，在校验通过后的 `flatMapMany` 中创建订阅或执行操作。缺少身份时返回 `UnAuthorizedException`，权限不足时返回 `AccessDenyException`。

| 订阅或操作 | 权限 |
| --- | --- |
| 设备消息、当前状态、诊断追踪 | `device-instance:query` |
| 设备指令下发、批量部署、批量状态同步 | `device-instance:save` |
| TCP、MQTT 客户端和服务端调试 | `network-config:save` |
| 仪表盘实时数据 | 校验登录身份，取值权限由对应业务实现判断。`dashboard:query` 用于查询仪表盘和指标定义 |
| 规则实例事件及日志 | `rule-instance:query`，由规则引擎组件注册查询动作 |
| 个人通知 | 仅限当前登录用户本人 |

## TCP 会话注册

TCP 服务端网关在创建设备会话时，先挂载当前连接，再交给 `DeviceSessionManager` 注册，保证上线事件处理期间查询会话时不会因连接列表为空而误判离线。已有会话仍通过会话回调接入后续连接，同一连接重复挂载由 `registerConnection` 去重。

实现与回归测试位于 `jetlinks-components/network-component/tcp-component` 下的 `TcpServerDeviceGateway.java` 和 `TcpServerDeviceGatewayTest.java`。
