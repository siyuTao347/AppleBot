package com.example.AppleBot;


import lombok.extern.slf4j.Slf4j;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@Slf4j
@MapperScan("com.example.AppleBot.mapper")
@SpringBootApplication
public class GetOfferSspApplication {
    public static void main(String[] args) {
         SpringApplication.run(GetOfferSspApplication.class, args);
    }

}
