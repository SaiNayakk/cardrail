package app.cardrail.network;

import app.cardrail.common.ledger.Ledger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Net settlement: at each cut-off, every member's position per currency is settled through the settlement bank
 * in one payment each way.
 */
@Service
public class Settlement {

    private static final Logger log = LoggerFactory.getLogger(Settlement.class);

    public record Item(String type, String acquirerId, String issuerId, String rrn, long amountCents,
                       long interchangeCents, long feeCents, String currency, long billingAmountCents,
                       String billingCurrency, String conversionRate, long interchangeBillingCents) {}

    public record Report(String settlementId, LocalDate businessDate, String memberId, String currency,
                         long netCents, List<Item> items) {}

    private final JdbcClient jdbc;
    private final Ledger ledger;
    private final TransactionTemplate tx;
    private final Clock clock;

    public Settlement(JdbcClient jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.ledger = new Ledger(jdbc);
        this.tx = tx;
        this.clock = clock;
    }

    /** Settles everything cleared since the last cut-off (per currency). Nothing to settle, nothing happens. */
    @Scheduled(fixedDelayString = "${network.settle-every:5m}", initialDelayString = "${network.settle-every:5m}")
    public Optional<String> settle() {
        return tx.execute(status -> {
            jdbc.sql("select pg_advisory_xact_lock(4242)").query(Object.class).single();
            Optional<String> first = settleUsd();
            Optional<String> inr = settleInr();
            return first.isPresent() ? first : inr;
        });
    }

    private Optional<String> settleUsd() {
        List<Long> records = jdbc.sql("""
                select id from clearing_records where status = 'ROUTED' and billing_settlement_id is null""")
                .query(Long.class).list();
        if (records.isEmpty()) {
            return Optional.empty();
        }
        String id = nextSettlementId();
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        jdbc.sql("insert into settlements (id, business_date, currency) values (?, ?, '840')").params(id, today).update();
        jdbc.sql("""
                update clearing_records
                set billing_settlement_id = ?,
                    settlement_id = case when currency = '840' then ? else settlement_id end
                where status = 'ROUTED' and billing_settlement_id is null""")
                .params(id, id).update();

        Map<String, Long> balances = ledger.balances("member:");
        var journal = Ledger.journal("stl:" + id, "Net settlement " + id + " (USD)");
        long sum = 0;
        boolean anyPosting = false;
        for (var entry : balances.entrySet()) {
            String key = entry.getKey();
            String member = key.substring("member:".length());
            if (member.contains(":")) {
                continue;
            }
            long net = entry.getValue();
            if (net == 0) {
                continue;
            }
            journal.move(net, key, "bank:settlement");
            anyPosting = true;
            int count = jdbc.sql("""
                    select count(*)::int from clearing_records
                    where billing_settlement_id = ? and ((acquirer_id = ? and currency = '840') or issuer_id = ?)""")
                    .params(id, member, member).query(Integer.class).single();
            jdbc.sql("""
                    insert into settlement_positions (settlement_id, member_id, net_cents, records, currency)
                    values (?, ?, ?, ?, '840')""")
                    .params(id, member, net, count).update();
            sum += net;
        }
        long fees = -ledger.balance("income:scheme-fees")
                - ledger.balance("income:fx-markup")
                - ledger.balance("fx:position:USD")
                - ledger.balance("bank:settlement");
        if (sum != fees) {
            throw new IllegalStateException("settlement " + id + " doesn't add up: positions " + sum + ", expected " + fees);
        }
        if (anyPosting) {
            ledger.post(journal);
        }
        log.info("Settlement {} (USD): {} records, {} cents net", id, records.size(), sum);
        return Optional.of(id);
    }

    private Optional<String> settleInr() {
        List<Long> records = jdbc.sql("""
                select id from clearing_records where status = 'ROUTED' and settlement_id is null and currency = '356'""")
                .query(Long.class).list();
        if (records.isEmpty()) {
            return Optional.empty();
        }
        String id = nextSettlementId();
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        jdbc.sql("insert into settlements (id, business_date, currency) values (?, ?, '356')").params(id, today).update();
        jdbc.sql("""
                update clearing_records set settlement_id = ?
                where status = 'ROUTED' and settlement_id is null and currency = '356'""")
                .param(id).update();

        Map<String, Long> balances = ledger.balances("member:");
        var journal = Ledger.journal("stl:" + id, "Net settlement " + id + " (INR)");
        long sum = 0;
        for (var entry : balances.entrySet()) {
            String key = entry.getKey();
            if (!key.endsWith(":INR")) {
                continue;
            }
            String member = key.substring("member:".length(), key.length() - ":INR".length());
            long net = entry.getValue();
            if (net == 0) {
                continue;
            }
            journal.move(net, key, "bank:settlement:INR");
            int count = jdbc.sql("""
                    select count(*)::int from clearing_records
                    where settlement_id = ? and acquirer_id = ? and currency = '356'""")
                    .params(id, member).query(Integer.class).single();
            jdbc.sql("""
                    insert into settlement_positions (settlement_id, member_id, net_cents, records, currency)
                    values (?, ?, ?, ?, '356')""")
                    .params(id, member, net, count).update();
            sum += net;
        }
        long expected = -ledger.balance("income:scheme-fees:INR")
                - ledger.balance("fx:position:INR")
                - ledger.balance("bank:settlement:INR");
        if (sum != expected) {
            throw new IllegalStateException("settlement " + id + " (INR) doesn't add up: positions " + sum + ", expected " + expected);
        }
        ledger.post(journal);
        log.info("Settlement {} (INR): {} records, {} paise net", id, records.size(), sum);
        return Optional.of(id);
    }

    private String nextSettlementId() {
        return "stl_" + LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString().replace("-", "") + "_"
                + jdbc.sql("select count(*) + 1 from settlements").query(Long.class).single();
    }

    /** A member's settlement reports after the one it last read (or all, from the first). */
    public List<Report> reports(String memberId, String afterSettlementId) {
        record Row(String settlementId, long netCents, LocalDate businessDate, String currency) {}
        List<Row> rows = jdbc.sql("""
                select p.settlement_id, p.net_cents, s.business_date, s.currency from settlement_positions p
                join settlements s on s.id = p.settlement_id
                where p.member_id = ?
                  and s.seq > coalesce((select seq from settlements where id = ?), 0)
                order by s.seq limit 20""")
                .params(memberId, afterSettlementId)
                .query(Row.class).list();
        return rows.stream().map(row -> new Report(row.settlementId(), row.businessDate(), memberId, row.currency(),
                row.netCents(), itemsFor(row.settlementId(), memberId, row.currency()))).toList();
    }

    private List<Item> itemsFor(String settlementId, String memberId, String currency) {
        if ("356".equals(currency)) {
            return jdbc.sql("""
                    select type, acquirer_id, issuer_id, rrn, amount_cents, interchange_cents, acquirer_fee_cents as fee_cents,
                           currency, coalesce(billing_amount_cents, amount_cents) as billing_amount_cents,
                           billing_currency, conversion_rate, interchange_billing_cents
                    from clearing_records
                    where settlement_id = ? and acquirer_id = ? and currency = '356'
                    order by id""")
                    .params(settlementId, memberId).query(Item.class).list();
        }
        return jdbc.sql("""
                select type, acquirer_id, issuer_id, rrn, amount_cents, interchange_cents,
                       case when acquirer_id = ? and currency = '840' then acquirer_fee_cents else issuer_fee_cents end as fee_cents,
                       currency, coalesce(billing_amount_cents, amount_cents) as billing_amount_cents,
                       billing_currency, conversion_rate, interchange_billing_cents
                from clearing_records
                where billing_settlement_id = ? and ((acquirer_id = ? and currency = '840') or issuer_id = ?)
                order by id""")
                .params(memberId, settlementId, memberId, memberId).query(Item.class).list();
    }
}
