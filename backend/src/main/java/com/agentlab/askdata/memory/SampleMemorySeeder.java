package com.agentlab.askdata.memory;

import com.agentlab.askdata.config.AskDataProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 使用内置示例库时，预置两条和示例数据配套的“业务口径”，演示长期记忆的召回效果。
 * 换成自己的数据库（BIZ_DB_INIT_SAMPLE=false）时不预置——别人的 GMV 口径会误导模型。
 */
@Component
public class SampleMemorySeeder implements ApplicationRunner {

    private final AskDataProperties props;
    private final LongTermMemory memory;

    public SampleMemorySeeder(AskDataProperties props, LongTermMemory memory) {
        this.props = props;
        this.memory = memory;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!props.getBizDb().isInitSampleData() || !memory.list().isEmpty()) {
            return;
        }
        memory.save("glossary",
                "GMV（成交额）= 状态为 PAID 的订单 amount 之和，不包含已退款（REFUNDED）和已取消（CANCELLED）的订单。",
                "GMV,成交额,销售额,营收");
        memory.save("glossary",
                "毛利 = SUM(order_item.quantity * (order_item.unit_price - product.cost))，只统计 PAID 订单。毛利率 = 毛利 / 成交额。",
                "毛利,毛利率,利润");
    }
}
