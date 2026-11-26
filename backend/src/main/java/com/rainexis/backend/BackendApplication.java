package com.rainexis.backend;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring Boot 应用程序入口
 * 扫描 com.rainexis.backend.mapper 包下的 MyBatis Mapper 接口
 */
@SpringBootApplication
@MapperScan("com.rainexis.backend.mapper")
@EnableScheduling
public class BackendApplication {

	/** 业务时间统一使用北京时间，与前端提交的本地时间、MySQL 时区保持一致 */
	public static final String APP_TIME_ZONE = "Asia/Shanghai";

	public static void main(String[] args) {
		// 必须在 Spring 启动前设置：LocalDateTime.now()、定时任务、JDBC 均依赖 JVM 默认时区。
		// 未设置时 Docker 镜像默认 UTC，会导致开始/截止时间判定比北京时间晚 8 小时。
		TimeZone.setDefault(TimeZone.getTimeZone(APP_TIME_ZONE));
		System.setProperty("user.timezone", APP_TIME_ZONE);
		SpringApplication.run(BackendApplication.class, args);
	}

}
