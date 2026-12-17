-- 预置两条“业务口径”记忆，演示长期记忆的召回效果
INSERT INTO agent_memory (category, content, keywords) VALUES
 ('glossary', 'GMV（成交额）= 状态为 PAID 的订单 amount 之和，不包含已退款（REFUNDED）和已取消（CANCELLED）的订单。', 'GMV,成交额,销售额,营收'),
 ('glossary', '毛利 = SUM(order_item.quantity * (order_item.unit_price - product.cost))，只统计 PAID 订单。毛利率 = 毛利 / 成交额。', '毛利,毛利率,利润');
