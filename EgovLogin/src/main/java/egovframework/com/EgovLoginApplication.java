package egovframework.com;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.egovframe.boot.security.EgovSecurityConfiguration;

@SpringBootApplication(exclude = EgovSecurityConfiguration.class)
@EnableDiscoveryClient
public class EgovLoginApplication {

	public static void main(String[] args) {
		SpringApplication.run(EgovLoginApplication.class, args);
	}

}
