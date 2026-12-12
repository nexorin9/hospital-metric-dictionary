package com.hospital.metricdict;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;

/**
 * 院内口径字典服务入口。常驻服务 + 浏览器实时界面，不是跑一次就退出的脚本。
 *
 * <p>排除 {@link DataSourceAutoConfiguration}：本服务的数据源由
 * {@code DictionaryConfiguration} 按环境变量显式装配（院内只读库，或 DICT_SAMPLE_MODE 的内存样例库），
 * 不让 Spring 用空 URL 造一个默认数据源把「未配置」这件事糊过去。
 *
 * <p>存储与术语服务凭据一律从环境变量读取（DB_URL / DB_USER / DB_PASSWORD、
 * FHIR_TERMINOLOGY_BASE / FHIR_TERMINOLOGY_TOKEN），不设默认值、不写死在代码里。
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class MetricDictionaryApplication {

    public static void main(String[] args) {
        SpringApplication.run(MetricDictionaryApplication.class, args);
    }
}