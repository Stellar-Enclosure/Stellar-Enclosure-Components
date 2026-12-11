# Stellar Enclosure Access Guard Starter (V2 Slim & Risk Probe)

[中文文档](README.zh-CN.md)

`stellar-enclosure-component-access-guard-starter` is a lightweight Spring Boot starter focused on two business-layer responsibilities that edge/network proxies (Cilium) and API gateways (Yuheng) cannot perform on deserialized Java method invocations:

1. **Distributed Business-Identity Allow/Deny Lists & Tianshu Dynamic Switches**
   - Multi-dimensional identity extraction (`@AccessGuard`, `@AllowListGuard`, `@GuardKey`, principal, trusted client IP with anti-XFF-spoofing `TrustedProxyMatcher`).
   - Dual-channel list evaluation:
     - **Static / Emergency lists via Tianshu YAML** (`global-static-deny`, per-rule `static-keys` / `static-cidrs`) compiled into immutable `Set` and IPv4/IPv6 `CidrRadixTrie`.
     - **Dynamic TTL lists via Redis ZSET + `RTopic` Zero-RTT Local Memory Mirror** (`AccessListManager` writes to Redis `ZSET` and broadcasts incremental `ADD`/`REM`/`REP` events over Redisson `RTopic`, serving hot-path lookups from local JVM memory with zero Redis RTT and periodic reconciliation).
   - Dynamic switches hot-refreshed from Spring `Environment` / Tianshu `DdcConfigurationChangedEvent` (`AccessGuardRuntimeRefresher`):
     - Global kill-switch (`enabled: true/false`),
     - Per-scene mode (`DISABLED`, `OBSERVE_ONLY` shadow collection, `ENFORCE`),
     - Per-scene emergency circuit-cut (`emergency-block-all: true` with `VIP_BYPASS` allow-list exemption).
2. **Data Warehouse Risk Control Probe (`RiskAccessEventV1`)**
   - Declarative `@RiskField(name = "...", path = "...", mask = PLAIN | HMAC_SHA256 | MASK_MOBILE | MASK_CARD)` parameter extraction via precompiled `MethodHandle`s.
   - Outputs single-line JSONL (`egon.risk.access.v1`, aligned with Yuheng `GatewayCallEventV1` via `traceId`) through `RiskEventSink` (default `LoggingRiskEventSink` on logger `egon.access.guard.risk.audit` for Grafana Alloy collection; override with a custom async Kafka `RiskEventSink` bean when direct streaming is required).

> Rate limiting, circuit breaking, timeout isolation, and business idempotency are intentionally **excluded** from this starter: use Cilium/Yuheng at the edge, Spring/Resilience4j (or `rpc-starter`'s self-contained local limiter) for single-node resilience, and business-key + distributed lock / DB unique constraints for idempotency.

## Quick Start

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
