package com.personal.finance.config;

import com.personal.finance.service.UserService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Brings the owner's account in line with the server settings every time the service starts, before anything else runs. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class OwnerBootstrap implements ApplicationRunner {

    private final UserService users;
    private final AppProperties properties;

    public OwnerBootstrap(UserService users, AppProperties properties) {
        this.users = users;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        users.syncOwner(properties);
    }
}
