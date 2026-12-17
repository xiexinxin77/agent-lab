-- 用确定性的取模运算批量生成数据（H2 的 SYSTEM_RANGE），每次启动数据一致；
-- 时间相对 CURRENT_DATE 生成，所以“上个月”“最近 7 天”这类问题永远有数据。

INSERT INTO region VALUES
 (1, '华东', '上海'), (2, '华东', '浙江'), (3, '华东', '江苏'),
 (4, '华南', '广东'), (5, '华南', '福建'),
 (6, '华北', '北京'), (7, '华北', '天津'),
 (8, '西南', '四川'), (9, '西南', '重庆'),
 (10, '华中', '湖北');

INSERT INTO product VALUES
 (1,  '星耀 X1 手机',     '手机', 3999.00, 2800.00),
 (2,  '星耀 X1 Pro 手机', '手机', 5999.00, 4100.00),
 (3,  '青春 S 手机',      '手机', 1599.00, 1150.00),
 (4,  '轻薄本 Air 14',    '电脑', 5499.00, 4200.00),
 (5,  '游戏本 Titan 16',  '电脑', 8999.00, 6900.00),
 (6,  '变频空调 1.5 匹',  '家电', 2899.00, 2050.00),
 (7,  '滚筒洗衣机 10kg',  '家电', 2399.00, 1700.00),
 (8,  '空气炸锅',         '家电',  399.00,  210.00),
 (9,  '羽绒服',           '服饰',  899.00,  420.00),
 (10, '运动鞋',           '服饰',  499.00,  230.00),
 (11, '纯棉 T 恤',        '服饰',   99.00,   35.00),
 (12, '坚果礼盒',         '食品',  168.00,   90.00),
 (13, '有机牛奶整箱',     '食品',   79.00,   48.00),
 (14, '咖啡豆 1kg',       '食品',  139.00,   70.00);

INSERT INTO customer
SELECT x,
       CONCAT('客户', LPAD(CAST(x AS VARCHAR), 4, '0')),
       CASE WHEN MOD(x, 2) = 0 THEN '女' ELSE '男' END,
       CASE WHEN MOD(x, 20) = 0 THEN '钻石' WHEN MOD(x, 7) = 0 THEN '金卡' WHEN MOD(x, 3) = 0 THEN '银卡' ELSE '普通' END,
       MOD(x * 7, 10) + 1,
       DATEADD('DAY', -MOD(x * 13, 900) - 30, CURRENT_DATE)
FROM SYSTEM_RANGE(1, 500) AS r(x);

INSERT INTO orders
SELECT x,
       MOD(x * 31, 500) + 1,
       CASE WHEN MOD(x, 17) = 0 THEN 'REFUNDED' WHEN MOD(x, 23) = 0 THEN 'CANCELLED' ELSE 'PAID' END,
       CASE MOD(x, 3) WHEN 0 THEN 'APP' WHEN 1 THEN '小程序' ELSE 'PC' END,
       0,
       DATEADD('MINUTE', MOD(x * 97, 1440), CAST(DATEADD('DAY', -MOD(x * 37, 400), CURRENT_DATE) AS TIMESTAMP))
FROM SYSTEM_RANGE(1, 4000) AS r(x);

-- 每单 1~3 个商品
INSERT INTO order_item
SELECT (o.id - 1) * 3 + k.x,
       o.id,
       MOD(o.id * 11 + k.x * 5, 14) + 1,
       MOD(o.id + k.x, 3) + 1,
       0
FROM orders o
JOIN SYSTEM_RANGE(1, 3) AS k(x) ON k.x <= MOD(o.id, 3) + 1;

-- 成交单价 = 标价打个折扣（0.85~1.0）
UPDATE order_item oi SET unit_price =
    (SELECT ROUND(p.price * (1 - MOD(oi.id, 4) * 0.05), 2) FROM product p WHERE p.id = oi.product_id);

UPDATE orders o SET amount =
    (SELECT SUM(oi.quantity * oi.unit_price) FROM order_item oi WHERE oi.order_id = o.id);
