-- 示例业务库：一个简化的电商
DROP TABLE IF EXISTS order_item;
DROP TABLE IF EXISTS orders;
DROP TABLE IF EXISTS product;
DROP TABLE IF EXISTS customer;
DROP TABLE IF EXISTS region;

CREATE TABLE region (
    id        INT PRIMARY KEY,
    name      VARCHAR(32) NOT NULL COMMENT '大区名称',
    province  VARCHAR(32) NOT NULL COMMENT '省份'
) COMMENT '地区维表';

CREATE TABLE customer (
    id            INT PRIMARY KEY,
    name          VARCHAR(64) NOT NULL COMMENT '客户姓名',
    gender        VARCHAR(8)  NOT NULL COMMENT '性别：男/女',
    level         VARCHAR(16) NOT NULL COMMENT '会员等级：普通/银卡/金卡/钻石',
    region_id     INT         NOT NULL COMMENT '所属地区，关联 region.id',
    registered_at DATE        NOT NULL COMMENT '注册日期'
) COMMENT '客户表';

CREATE TABLE product (
    id        INT PRIMARY KEY,
    name      VARCHAR(64)    NOT NULL COMMENT '商品名称',
    category  VARCHAR(32)    NOT NULL COMMENT '品类：手机/电脑/家电/服饰/食品',
    price     DECIMAL(10, 2) NOT NULL COMMENT '标价（元）',
    cost      DECIMAL(10, 2) NOT NULL COMMENT '成本（元）'
) COMMENT '商品表';

CREATE TABLE orders (
    id           INT PRIMARY KEY,
    customer_id  INT            NOT NULL COMMENT '下单客户，关联 customer.id',
    status       VARCHAR(16)    NOT NULL COMMENT '状态：PAID 已支付 / REFUNDED 已退款 / CANCELLED 已取消',
    channel      VARCHAR(16)    NOT NULL COMMENT '渠道：APP/小程序/PC',
    amount       DECIMAL(12, 2) NOT NULL COMMENT '订单实付金额（元）',
    created_at   TIMESTAMP      NOT NULL COMMENT '下单时间'
) COMMENT '订单表';

CREATE TABLE order_item (
    id          INT PRIMARY KEY,
    order_id    INT            NOT NULL COMMENT '关联 orders.id',
    product_id  INT            NOT NULL COMMENT '关联 product.id',
    quantity    INT            NOT NULL COMMENT '购买数量',
    unit_price  DECIMAL(10, 2) NOT NULL COMMENT '成交单价（元）'
) COMMENT '订单明细表';
