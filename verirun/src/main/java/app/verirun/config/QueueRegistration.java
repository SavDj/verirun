package app.verirun.config;

import com.github.sonus21.rqueue.core.RqueueEndpointManager;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!worker")
public class QueueRegistration implements SmartInitializingSingleton {

    private final RqueueEndpointManager endpointManager;
    private final String jobQueueName;

    public QueueRegistration(
            RqueueEndpointManager endpointManager,
            @Value("${app.queue.job-name:verirun:job-queue}") String jobQueueName) {
        this.endpointManager = endpointManager;
        this.jobQueueName = jobQueueName;
    }

    @Override
    public void afterSingletonsInstantiated() {
        endpointManager.registerQueue(jobQueueName);
    }
}
