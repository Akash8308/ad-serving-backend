package com.adserve.config;

import com.adserve.shared.UnitOfWork;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** UnitOfWork backed by the JPA transaction manager; JdbcTemplate work joins the same transaction (LLD 2.1). */
public final class SpringUnitOfWork implements UnitOfWork {
    private final TransactionTemplate tx;

    public SpringUnitOfWork(PlatformTransactionManager transactions) {
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }
}
