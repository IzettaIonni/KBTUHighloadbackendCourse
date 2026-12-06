package kz.insar.blogplatform.async;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * True when blog.kafka.bootstrap is set and not blank (an empty value in YAML is still "present", so
 * ConditionalOnProperty would match it).
 */
public class KafkaConfiguredCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        var bootstrap = context.getEnvironment().getProperty("blog.kafka.bootstrap", "");
        return !bootstrap.isBlank();
    }
}
