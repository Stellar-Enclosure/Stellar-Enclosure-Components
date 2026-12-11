# Stellar Enclosure Access Guard Starter（V2 瘦身与风控探针版）

[English](README.md)

`stellar-enclosure-component-access-guard-starter` 是一个极简、高内聚的 Spring Boot Starter，聚焦网络层（Cilium）与网关层（Yuheng）无法在反序列化 Java 业务方法入参上完成的两项核心职责：

1. **分布式业务身份黑白名单 + 天枢（Tianshu）动态开关**
   - 声明式方法级特征提取（`@AccessGuard`、`@AllowListGuard`、`@GuardKey`、`Principal` 及防 XFF 伪造的 `TrustedProxyMatcher`）。
   - 双通道名单合并判定：
     - **天枢静态 / 应急名单**：`global-static-deny` 与场景级 `static-keys` / `static-cidrs`，编译为不可变 `Set` 与 IPv4/IPv6 `CidrRadixTrie`。
     - **Redis 动态 TTL 名单 + 本地内存零 RTT 镜像**：通过 `AccessListManager` 写入 Redis `ZSET`（`score = expireAtMillis`）并经 Redisson `RTopic` 毫秒级广播 `ADD`/`REM`/`REP` 增量事件到所有业务 Pod 本地内存，热路径纯内存 $O(1)$ 查找（零 Redis RTT），辅以定时兜底对账与溢出降级保护。
   - **天枢动态开关热生效**（`AccessGuardRuntimeRefresher` 自动监听 `DdcConfigurationChangedEvent` 无环重绑定）：
     - 全局一键旁路总开关（`enabled`）；
     - 场景运行模式动态切换（`DISABLED` / `OBSERVE_ONLY` 影子采集不拦截 / `ENFORCE` 正式拦截）；
     - 场景紧急一键封禁（`emergency-block-all: true`，支持 `VIP_BYPASS` 白名单内部账号豁免）。
2. **数仓风控特征采集探针（`RiskAccessEventV1`）**
   - 通过 `@RiskField(name = "...", path = "...", mask = PLAIN | HMAC_SHA256 | MASK_MOBILE | MASK_CARD)` 与预编译 `MethodHandle` 零反射提取业务入参，统一完成 PII 脱敏与 HMAC-SHA256 哈希。
   - 输出单行 JSONL 事件（`egon.risk.access.v1`，通过 `traceId` 与 Yuheng `GatewayCallEventV1` 串联）：默认走独立 Logger `egon.access.guard.risk.audit`（零 Kafka 依赖，无缝对接集群现有 Grafana Alloy DaemonSet）；需要低延迟直推 Kafka 时实现 `RiskEventSink` Bean 即可覆盖。

> **职责边界声明**：本组件已彻底移除分布式/单机限流、惩罚盒、逻辑配额（幂等）、线程池超时隔离与 Fallback 降级。边缘网络防护归 Cilium/Yuheng，单机弹性保护归 Spring 7 / Resilience4j（`rpc-starter` 已内置零 Redis 依赖的单机并发与物理 QPS 保护），业务幂等归业务服务按唯一业务键 + 分布式锁 + DB 唯一约束自建。

## 快速配置示例

```yaml
egon:
  cola:
    component:
      access-guard:
        enabled: true
        storage: REDISSON
        key:
          hmac-secret: "${ACCESS_GUARD_HMAC_SECRET}"
        risk-audit:
          enabled: true
          biz-code: payment
          app-name: payment-server
          env: prod
          hmac-secret-id: v1
          default-success-sample-rate: 0.10
        global-static-deny:
          keys: ["u_global_bad"]
        rules:
          payment.withdraw:
            mode: ENFORCE
            emergency-block-all: false
            deny-list:
              enabled: true
            allow-list:
              enabled: true
              mode: VIP_BYPASS
              static-keys: ["u_ops_smoke"]
            observability:
              risk-success-sample-rate: 1.0
```

```java
@AccessGuard("payment.withdraw")
public WithdrawResult withdraw(
        @GuardKey("userId") String userId,
        @RiskField(name = "mobile_hmac", mask = RiskMaskStrategy.HMAC_SHA256) String mobile,
        @RiskField(name = "amount_fen", path = "amountFen") WithdrawCmd cmd
) {
    ...
}
```
