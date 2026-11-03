package com.funkb.platform.datasource;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DataSourceScheduler {

    private final DataSourceService dataSources;

    public DataSourceScheduler(DataSourceService dataSources) {
        this.dataSources = dataSources;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void syncDue() {
        dataSources.syncDue();
    }
}
