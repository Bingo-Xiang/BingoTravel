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
        app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("providers",api));
        app.setDefaultProperties(Map.of("server.address",host,"server.port",port,
                "spring.mvc.converters.preferred-json-mapper","gson",
                "spring.main.banner-mode","off","spring.application.name","bingo-travel"));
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
                        .allowedMethods("GET","POST","OPTIONS").allowCredentials(true).exposedHeaders("Server-Timing");
            }
        };
    }
}
