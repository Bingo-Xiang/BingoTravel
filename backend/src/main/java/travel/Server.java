package travel;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.web.servlet.config.annotation.*;

@SpringBootApplication
public class Server {
    static Map<String,String> settings() throws IOException {
        Map<String,String> env = new HashMap<>();
        Path file = Path.of(".env");
        if (Files.exists(file)) for (String line : Files.readAllLines(file)) {
            String[] parts = line.strip().split("=",2);
            if (parts.length!=2 || parts[0].startsWith("#")) continue;
            String value = parts[1].replaceFirst("\\s+#.*$","").strip();
            if (value.matches("(['\"]).*\\1")) value = value.substring(1,value.length()-1);
            env.put(parts[0].strip(),value);
        }
        env.putAll(System.getenv());
        return env;
    }


    public static void main(String[] args) throws IOException {
        Providers api = new Providers(settings());
        start(api,api.setting("HOST","0.0.0.0"),Integer.parseInt(api.setting("PORT","8000")),args);
    }

    static ServletWebServerApplicationContext start(Providers api, String host, int port, String... args) {
        var app = new SpringApplication(Server.class);
        app.addInitializers(ctx -> ((GenericApplicationContext)ctx).registerBean("providers",Providers.class,()->api));
        var settings = new HashMap<String,Object>();
        settings.put("server.address",host);
        settings.put("server.port",port);
        settings.put("spring.mvc.converters.preferred-json-mapper","gson");
        settings.put("spring.main.banner-mode","off");
        settings.put("spring.application.name","bingo-travel");
        String url=api.setting("TRAVEL_DB_URL","");
        settings.put("travel.history.enabled",!url.isEmpty());
        if (url.isEmpty()) {
            settings.put("spring.autoconfigure.exclude",
                    "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"+
                    "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration");
        } else {
            if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("Expected PostgreSQL JDBC URL");
            settings.put("spring.datasource.url",url);
            settings.put("spring.datasource.username",api.setting("TRAVEL_DB_USER","bingo"));
            settings.put("spring.datasource.password",api.config.getOrDefault("TRAVEL_DB_PASSWORD",""));
            settings.put("spring.datasource.hikari.connection-timeout",3000);
            settings.put("spring.datasource.hikari.maximum-pool-size",10);
            settings.put("spring.flyway.default-schema","bingo_history");
            settings.put("spring.flyway.clean-disabled",true);
            settings.put("mybatis-plus.configuration.map-underscore-to-camel-case",true);
        }
        settings.put("spring.data.redis.repositories.enabled",false);
        if (Boolean.parseBoolean(api.setting("REDIS_ENABLED","false"))) {
            String timeout = api.setting("REDIS_TIMEOUT_MS","350")+"ms";
            settings.put("spring.data.redis.host",api.setting("REDIS_HOST","127.0.0.1"));
            settings.put("spring.data.redis.port",api.setting("REDIS_PORT","6379"));
            settings.put("spring.data.redis.database",api.setting("REDIS_DATABASE","0"));
            settings.put("spring.data.redis.ssl.enabled",api.setting("REDIS_SSL","false"));
            settings.put("spring.data.redis.connect-timeout",timeout);
            settings.put("spring.data.redis.timeout",timeout);
            for (String key:List.of("username","password")) {
                String value=api.setting("REDIS_"+key.toUpperCase(Locale.ROOT),"");
                if (!value.isBlank()) settings.put("spring.data.redis."+key,value);
            }
        }
        app.setDefaultProperties(settings);
        return (ServletWebServerApplicationContext)app.run(args);
    }

    @Bean Gson gson() { return Json.JSON; }

    @Bean(destroyMethod="shutdownNow")
    ExecutorService lookups() { return Executors.newFixedThreadPool(18); }

    @Bean WebMvcConfigurer cors(Providers api) {
        var origins = api.setting("CORS_ORIGINS","http://localhost:5173,http://localhost:3000,http://127.0.0.1:5173,http://127.0.0.1:3000");
        return new WebMvcConfigurer() {
            @Override public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/**").allowedOriginPatterns(origins.split("\\s*,\\s*"))
                        .allowedMethods("GET","POST","PUT","DELETE","OPTIONS").allowCredentials(true).exposedHeaders("Server-Timing");
            }
        };
    }
}
