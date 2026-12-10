package top.egon.cola.component.dtp.admin.trigger.model;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import top.egon.cola.component.dtp.domain.model.entity.ExecutorUpdateCommand;

/**
 * @author      有罗敷的马同学
 * @description 虚拟线程执行器并发限制调整请求
 * @Date        上午12:20 2026/6/30
 **/
@Getter
@Setter
@ToString
public class VirtualLimitRequest {

    @NotNull(groups = ExecutorUpdateCommand.VirtualLimit.class)
    @Positive(groups = ExecutorUpdateCommand.VirtualLimit.class)
    @Schema(description = "Positive virtual thread concurrency limit", minimum = "1")
    private Integer concurrencyLimit;

    @Schema(description = "Operator identifier for audit trail")
    private String operator;

}
