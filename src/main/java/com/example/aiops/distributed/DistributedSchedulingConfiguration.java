package com.example.aiops.distributed;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class DistributedSchedulingConfiguration {}
