package com.agentlab.askdata.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;

/**
 * 两个数据源：
 *  - app 库（@Primary）：应用自己的数据，比如长期记忆。
 *  - biz 库：被“问数”的业务库。Agent 只能通过 run_sql 工具只读访问它。
 * 把两者分开是生产里的常见做法：业务库给 Agent 的账号应该只有 SELECT 权限。
 */
@Configuration
public class DataSourceConfig {

    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    public DataSourceProperties appDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean
    @Primary
    public DataSource appDataSource(DataSourceProperties appDataSourceProperties) {
        return appDataSourceProperties.initializeDataSourceBuilder().build();
    }

    @Bean
    @Primary
    public JdbcTemplate appJdbcTemplate(DataSource appDataSource) {
        return new JdbcTemplate(appDataSource);
    }

    @Bean
    public DataSource bizDataSource(AskDataProperties props) {
        AskDataProperties.BizDb db = props.getBizDb();
        DataSource ds = DataSourceBuilder.create()
                .url(db.getUrl())
                .username(db.getUsername())
                .password(db.getPassword())
                .build();
        if (db.isInitSampleData()) {
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
            populator.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
            populator.addScript(new ClassPathResource("db/biz-schema.sql"));
            populator.addScript(new ClassPathResource("db/biz-data.sql"));
            populator.execute(ds);
        }
        return ds;
    }

    @Bean
    public JdbcTemplate bizJdbcTemplate(@Qualifier("bizDataSource") DataSource bizDataSource) {
        JdbcTemplate t = new JdbcTemplate(bizDataSource);
        t.setQueryTimeout(15);   // 秒，防止模型写出的慢 SQL 拖垮数据库
        t.setMaxRows(1000);      // 硬上限，返回给模型时还会再截断
        return t;
    }
}
