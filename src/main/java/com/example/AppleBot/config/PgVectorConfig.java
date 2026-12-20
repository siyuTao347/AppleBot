package com.example.AppleBot.config;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;


@Configuration
public class  PgVectorConfig{
    private HikariDataSource pgDataSource;

    @Bean("pgvectorJdbcTemplate")
    public JdbcTemplate pgvectorJdbcTemplate(ApplePgVectorProperties props){
        HikariDataSource ds = new HikariDataSource();
        ds.setPoolName("pgvector-hikari");
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setJdbcUrl(props.getJdbcUrl());
        ds.setUsername(props.getUsername());
        ds.setPassword(props.getPassword());
        ds.setMaximumPoolSize(12);
        ds.setConnectionTimeout(3000);
        this.pgDataSource = ds;
        return new JdbcTemplate(ds);
    }

    @PreDestroy
    public void close(){
        if(pgDataSource != null){
            pgDataSource.close();
        }
    }

}
