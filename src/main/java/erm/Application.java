package erm;

import java.util.Map;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude=DataSourceAutoConfiguration.class)
@EnableScheduling
public class Application {
    public static void main(String[] args) {
        String role=System.getenv("ROLE");
        int port=switch(role){
            case "api" -> 8080;
            case "coordinator" -> 8081;
            case "storage" -> 8082;
            case "matching" -> 8083;
            default -> throw new IllegalArgumentException("Unknown ROLE");
        };
        SpringApplication app=new SpringApplication(Application.class);
        app.setDefaultProperties(Map.of("server.port",port,"role",role));
        app.run(args);
    }
}
