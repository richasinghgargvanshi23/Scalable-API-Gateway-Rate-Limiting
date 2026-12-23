package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.RequestOutcome;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class RequestLogRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @Test
    void emptyBatchDoesNotTouchTheDatabase() {
        DatabaseClient databaseClient = mock(DatabaseClient.class);

        StepVerifier.create(new RequestLogRepository(databaseClient).insertAll(List.of()))
                .expectNext(0L)
                .verifyComplete();
        verifyNoInteractions(databaseClient);
    }

    @Test
    void bindsEveryRowIntoOneStatementAndSumsTheUpdateCounts() {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        Result first = mock(Result.class);
        Result second = mock(Result.class);
        when(connection.createStatement(RequestLogRepository.INSERT_SQL)).thenReturn(statement);
        when(first.getRowsUpdated()).thenReturn(Mono.just(1L));
        when(second.getRowsUpdated()).thenReturn(Mono.just(1L));
        when(statement.execute()).thenAnswer(invocation -> Flux.just(first, second));

        RequestLogEntry authenticated = new RequestLogEntry(Uuid7.next(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "orders", "GET", "/api/orders/1", 200,
                RequestOutcome.SUCCESS, 12, false, "203.0.113.7", "gateway-1", NOW);
        RequestLogEntry anonymous = new RequestLogEntry(Uuid7.next(), UUID.randomUUID(), null, null, null, null,
                "GET", "/unknown", 404, RequestOutcome.ROUTE_NOT_FOUND, 1, false, null, "gateway-1", NOW);

        StepVerifier.create(RequestLogRepository.executeBatch(connection, List.of(authenticated, anonymous)))
                .expectNext(2L)
                .verifyComplete();

        InOrder order = inOrder(statement);
        order.verify(statement).bind(0, authenticated.logId());
        order.verify(statement).bind(1, authenticated.requestId());
        order.verify(statement).add();
        order.verify(statement).bind(0, anonymous.logId());
        order.verify(statement).bind(1, anonymous.requestId());
        verify(statement, times(1)).add();

        // SMALLINT status code is bound as Short; the enum as its name; nulls with an explicit type.
        verify(statement).bind(8, (short) 200);
        verify(statement).bind(8, (short) 404);
        verify(statement).bind(9, "ROUTE_NOT_FOUND");
        verify(statement).bind(12, "203.0.113.7");
        verify(statement).bindNull(12, String.class);
        verify(statement).bindNull(2, UUID.class);
        verify(statement).bindNull(5, String.class);
        verify(statement, never()).bindNull(anyInt(), eq(Short.class));
    }

    @Test
    void insertStatementCastsTheClientIpToInetAndSkipsExistingLogIds() {
        assertThat(RequestLogRepository.INSERT_SQL)
                .contains("CAST($13 AS inet)")
                .contains("ON CONFLICT (log_id) DO NOTHING")
                .doesNotContain("headers", "query", "body");
    }

    // One transaction per batch (Phase 12): one commit instead of one per row; never a connection left in a transaction.

    private static RequestLogEntry entry() {
        return new RequestLogEntry(Uuid7.next(), UUID.randomUUID(), null, null, null, null, "GET", "/x", 200,
                RequestOutcome.SUCCESS, 1, false, null, "gateway-1", NOW);
    }

    private static Connection transactionalConnection(Statement statement) {
        Connection connection = mock(Connection.class);
        when(connection.beginTransaction()).thenAnswer(invocation -> Mono.empty());
        when(connection.commitTransaction()).thenAnswer(invocation -> Mono.empty());
        when(connection.rollbackTransaction()).thenAnswer(invocation -> Mono.empty());
        when(connection.createStatement(RequestLogRepository.INSERT_SQL)).thenReturn(statement);
        return connection;
    }

    @Test
    void theWholeBatchIsCommittedOnceAfterTheStatement() {
        Statement statement = mock(Statement.class);
        Result result = mock(Result.class);
        when(result.getRowsUpdated()).thenReturn(Mono.just(3L));
        when(statement.execute()).thenAnswer(invocation -> Flux.just(result));
        Connection connection = transactionalConnection(statement);

        StepVerifier.create(RequestLogRepository.executeInTransaction(connection, List.of(entry(), entry(), entry())))
                .expectNext(3L)
                .verifyComplete();

        InOrder order = inOrder(connection, statement);
        order.verify(connection).beginTransaction();
        order.verify(statement).execute();
        order.verify(connection).commitTransaction();
        verify(connection, times(1)).commitTransaction();
        verify(connection, never()).rollbackTransaction();
    }

    @Test
    void aFailedBatchIsRolledBackAndTheFailureIsPassedOn() {
        Statement statement = mock(Statement.class);
        when(statement.execute()).thenAnswer(invocation -> Flux.error(new IllegalStateException("insert failed")));
        Connection connection = transactionalConnection(statement);

        StepVerifier.create(RequestLogRepository.executeInTransaction(connection, List.of(entry())))
                .expectErrorMessage("insert failed")
                .verify();

        verify(connection).rollbackTransaction();
        verify(connection, never()).commitTransaction();
    }

    @Test
    void aCancelledBatchIsRolledBack() {
        // The writer abandons an insert after insert-timeout by cancelling it.
        Statement statement = mock(Statement.class);
        when(statement.execute()).thenAnswer(invocation -> Flux.never());
        Connection connection = transactionalConnection(statement);

        StepVerifier.create(RequestLogRepository.executeInTransaction(connection, List.of(entry())))
                .expectSubscription()
                .thenCancel()
                .verify();

        verify(connection).rollbackTransaction();
        verify(connection, never()).commitTransaction();
    }

    @Test
    void aBatchCancelledWhileBeginIsInFlightIsRolledBack() {
        Statement statement = mock(Statement.class);
        Connection connection = transactionalConnection(statement);
        when(connection.beginTransaction()).thenAnswer(invocation -> Mono.never());

        StepVerifier.create(RequestLogRepository.executeInTransaction(connection, List.of(entry())))
                .expectSubscription()
                .thenCancel()
                .verify();

        verify(connection).rollbackTransaction();
        verify(connection, never()).commitTransaction();
        verify(connection, never()).createStatement(RequestLogRepository.INSERT_SQL);
    }
}
