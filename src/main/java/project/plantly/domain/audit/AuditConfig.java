package project.plantly.domain.audit;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

// 스케줄링(@EnableScheduling)은 RejoinConfig 가 이미 켠다.
@Configuration
@EnableConfigurationProperties(AuditRetentionProperties.class)
public class AuditConfig {
}
