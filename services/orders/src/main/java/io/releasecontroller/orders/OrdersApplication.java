package io.releasecontroller.orders;

import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Profiles;

@SpringBootApplication
public class OrdersApplication {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(OrdersApplication.class);
        if (isSandboxFaultBuild()) {
            application.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) event -> {
                String environment = event.getEnvironment().getProperty("RELEASE_ENVIRONMENT", "local");
                if (!Set.of("local", "kind", "sandbox").contains(environment)) {
                    throw new IllegalStateException("The sandbox fault binary is disabled in " + environment);
                }
            });
        }
        var context = application.run(args);
        if (context.getEnvironment().acceptsProfiles(Profiles.of("migrate"))) {
            System.exit(SpringApplication.exit(context));
        }
    }

    static boolean isLegacyBuild() {
        return OrdersApplication.class.getResource("/legacy-schema-enabled") != null;
    }

    static boolean isSandboxFaultBuild() {
        return OrdersApplication.class.getResource("/sandbox-fault-enabled") != null;
    }
}
