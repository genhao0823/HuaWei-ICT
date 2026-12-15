package cloide.server.module.system;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 每个中控 JVM 一个稳定实例标识；连接归属与派发租约共用它。 */
@Component
public class ClusterInstanceIdentity {
    private final String id = UUID.randomUUID().toString();

    public String id() {
        return id;
    }
}
