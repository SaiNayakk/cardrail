package app.cardrail.network;

import app.cardrail.common.ApiException;
import app.cardrail.common.clearing.ClearingFile;
import app.cardrail.common.clearing.ClearingFile.Record;
import app.cardrail.common.clearing.ClearingFile.Type;
import app.cardrail.common.ledger.Ledger;
import app.cardrail.common.trace.TraceReporter;
import app.cardrail.iso8583.ConversionRate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Clearing: members send Railnet files of what they want settled, and Railnet checks each record against what it
 * saw, routes it to the other side, works out interchange, FX conversion and its own fees, and books what each
 * member now owes or is owed. Money moves later, at the settlement cut-off ({@link Settlement}).
 */
@Service
public class Clearing {

    private static final Logger log = LoggerFactory.getLogger(Clearing.class);

    public record Rejected(String type, String rrn, String reason) {}

    public record Result(String fileId, int accepted, List<Rejected> rejected) {}

    public record OutFile(long seq, String fileId, String content) {}

    private final NetworkProperties props;
    private final JdbcClient jdbc;
    private final Routing routing;
    private final Fees fees;
    private final FxRates fx;
    private final Ledger ledger;
    private final TraceReporter trace;
    private final Clock clock;

    public Clearing(NetworkProperties props, JdbcClient jdbc, Routing routing, Fees fees, FxRates fx,
                    TraceReporter trace, Clock clock) {
        this.props = props;
        this.jdbc = jdbc;
        this.routing = routing;
        this.fees = fees;
        this.fx = fx;
        this.ledger = new Ledger(jdbc);
        this.trace = trace;
        this.clock = clock;
    }

    @Transactional
    public Result receive(String content) {
        ClearingFile.Parsed file;
        try {
            file = ClearingFile.parse(content);
        } catch (ClearingFile.ClearingException e) {
            throw ApiException.invalid("unreadable_file", e.getMessage());
        }
        var header = file.header();
        String sender = header.sender();
        if (!props.institutionId().equals(header.receiver()) || !isMember(sender)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not_a_member", "this file isn't from a member to Railnet");
        }
        long total = file.records().stream().mapToLong(Record::amountCents).sum();
        Long inSeq = jdbc.sql("""
                insert into clearing_files (file_id, direction, member_id, business_date, content, records, total_cents)
                values (?, 'IN', ?, ?, ?, ?, ?) on conflict (direction, member_id, file_id) do nothing returning seq""")
                .params(header.fileId(), sender, header.businessDate(), content, file.records().size(), total)
                .query(Long.class).optional().orElse(null);
        if (inSeq == null) {
            throw new ApiException(HttpStatus.CONFLICT, "duplicate_file", "file " + header.fileId() + " was received before");
        }

        List<Rejected> rejected = new ArrayList<>();
        Map<String, List<Record>> outgoing = new LinkedHashMap<>();
        List<Long> routedIds = new ArrayList<>();
        for (Record r : file.records()) {
            Decision d = decide(sender, r);
            if (d.reason() != null) {
                rejected.add(new Rejected(r.type().name(), r.rrn(), d.reason()));
                jdbc.sql("""
                        insert into clearing_records (in_file_seq, type, acquirer_id, issuer_id, rrn, amount_cents, currency,
                                                      billing_amount_cents, billing_currency, conversion_rate, status, reject_reason)
                        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'REJECTED', ?)""")
                        .params(inSeq, r.type().name(), r.acquirerId(), r.issuerId(), r.rrn(), r.amountCents(),
                                r.currency(), r.billingAmountCents(), r.effectiveBillingCurrency(), r.conversionRate(),
                                d.reason()).update();
                continue;
            }
            Long id = jdbc.sql("""
                    insert into clearing_records (in_file_seq, type, acquirer_id, issuer_id, rrn, amount_cents, currency,
                                                  billing_amount_cents, billing_currency, conversion_rate,
                                                  interchange_cents, interchange_billing_cents,
                                                  acquirer_fee_cents, issuer_fee_cents, status)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ROUTED')
                    on conflict (type, acquirer_id, rrn) where status = 'ROUTED' do nothing returning id""")
                    .params(inSeq, r.type().name(), r.acquirerId(), d.issuer(), r.rrn(), r.amountCents(), r.currency(),
                            d.billingAmountCents(), FxRates.USD, d.conversionRate(), d.interchange(), d.interchangeBilling(),
                            d.acquirerFee(), d.issuerFee())
                    .query(Long.class).optional().orElse(null);
            if (id == null) {
                rejected.add(new Rejected(r.type().name(), r.rrn(), "presented before"));
                continue;
            }
            routedIds.add(id);
            Record enriched = r.withIssuer(d.issuer())
                    .withInterchange(d.interchange(), d.interchangeBilling())
                    .withBilling(d.billingAmountCents(), FxRates.USD, d.conversionRate());
            book(enriched, d);
            String to = r.type() == Type.CHARGEBACK ? r.acquirerId() : d.issuer();
            outgoing.computeIfAbsent(to, k -> new ArrayList<>()).add(enriched);
            trace.note(r.rrn(), Parties.RAILNET,
                    r.type() == Type.CHARGEBACK ? Parties.acquirer(r.acquirerId()) : Parties.issuer(d.issuer()),
                    "Cleared: " + describe(r.type()) + " of " + formatMoney(r.amountCents(), r.currency())
                            + (FxRates.INR.equals(r.currency()) ? " (" + dollars(d.billingAmountCents()) + ")" : "")
                            + (d.interchangeBilling() > 0 ? ", interchange " + dollars(d.interchangeBilling()) : ""),
                    Map.of("file", header.fileId(), "type", r.type().name()));
        }

        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        outgoing.forEach((member, records) -> {
            String outId = "RN-" + member + "-" + inSeq;
            String out = ClearingFile.write(new ClearingFile.Header(outId, props.institutionId(), member, today,
                    LocalDateTime.now(clock.withZone(ZoneOffset.UTC))), records);
            long seq = jdbc.sql("""
                    insert into clearing_files (file_id, direction, member_id, business_date, content, records, total_cents)
                    values (?, 'OUT', ?, ?, ?, ?, ?) returning seq""")
                    .params(outId, member, today, out, records.size(), records.stream().mapToLong(Record::amountCents).sum())
                    .query(Long.class).single();
            for (Record r : records) {
                jdbc.sql("update clearing_records set out_file_seq = ? where type = ? and acquirer_id = ? and rrn = ? and status = 'ROUTED' and in_file_seq = ?")
                        .params(seq, r.type().name(), r.acquirerId(), r.rrn(), inSeq).update();
            }
        });
        log.info("Clearing file {} from {}: {} routed, {} rejected", header.fileId(), sender, routedIds.size(), rejected.size());
        return new Result(header.fileId(), routedIds.size(), rejected);
    }

    /**
     * Files Railnet has for a member, after the last one it took, stopping before any file whose clearing record
     * still has an unacknowledged stand-in advice (0120) so the issuer records the authorisation first. An advice
     * older than {@link #ADVICE_HOLD} no longer holds anything back: one the issuer keeps refusing must not stop its
     * clearing for good, and a record that arrives first is held in the issuer's suspense and still balances.
     */
    static final java.time.Duration ADVICE_HOLD = java.time.Duration.ofMinutes(15);

    public List<OutFile> outgoing(String member, long afterSeq) {
        List<OutFile> files = jdbc.sql("""
                select seq, file_id, content from clearing_files
                where direction = 'OUT' and member_id = ? and seq > ? order by seq limit 50""")
                .params(member, afterSeq).query(OutFile.class).list();
        if (files.isEmpty()) {
            return files;
        }
        Long blockedFromSeq = jdbc.sql("""
                select r.out_file_seq
                from clearing_records r
                join advices a on a.issuer_id = r.issuer_id and a.acquirer_id = r.acquirer_id and a.rrn = r.rrn
                where r.out_file_seq > ?
                  and r.issuer_id = ?
                  and r.type = 'SALE'
                  and r.status = 'ROUTED'
                  and a.mti = '0120'
                  and a.acknowledged_at is null
                  and a.created_at > now() - make_interval(secs => ?)
                order by r.out_file_seq
                limit 1""")
                .params(afterSeq, member, ADVICE_HOLD.toSeconds()).query(Long.class).optional().orElse(null);
        if (blockedFromSeq == null) {
            return files;
        }
        return files.stream().filter(f -> f.seq() < blockedFromSeq).toList();
    }

    record Decision(String reason, String issuer, long billingAmountCents, String conversionRate,
                    long interchange, long interchangeBilling, long acquirerFee, long issuerFee) {
        static Decision reject(String reason) {
            return new Decision(reason, null, 0, null, 0, 0, 0, 0);
        }
    }

    private Decision decide(String sender, Record r) {
        if (!FxRates.USD.equals(r.currency()) && !FxRates.INR.equals(r.currency())) {
            return Decision.reject("Railnet clears in USD or INR only");
        }
        if (!FxRates.USD.equals(r.effectiveBillingCurrency())) {
            return Decision.reject("billing currency must be USD");
        }
        if (r.amountCents() <= 0) {
            return Decision.reject("no amount");
        }
        return switch (r.type()) {
            case SALE, CREDIT -> {
                if (!sender.equals(r.acquirerId())) {
                    yield Decision.reject("only the acquirer presents its own transactions");
                }
                var auth = approvedAuthorisation(r.acquirerId(), r.rrn());
                if (auth.isEmpty()) {
                    yield Decision.reject("no approved authorisation with this reference");
                }
                if (!r.currency().equals(auth.get().currency())) {
                    yield Decision.reject("currency doesn't match authorisation");
                }
                if (r.amountCents() > auth.get().amountCents()) {
                    yield Decision.reject("more than was authorised");
                }
                String rate = FxRates.USD.equals(r.currency()) ? null
                        : (auth.get().conversionRate() != null ? auth.get().conversionRate() : fx.inrToUsdRateField10());
                long billing = FxRates.USD.equals(r.currency()) ? r.amountCents()
                        : resolveBilling(r.amountCents(), auth.get().amountCents(), auth.get().billingAmountCents(), rate);
                if (r.conversionRate() != null && (!r.conversionRate().equals(rate) || r.billingAmountCents() != billing)) {
                    yield Decision.reject("billing amount doesn't match conversion rate");
                }
                String issuer = auth.get().issuerId();
                if (r.type() == Type.CREDIT) {
                    yield new Decision(null, issuer, billing, rate, 0, 0, 0, 0);
                }
                String funding = routing.route(r.bin()).map(Routing.Range::funding).orElse("DEBIT");
                if (FxRates.USD.equals(r.currency())) {
                    long inter = fees.fee("interchange:" + funding, r.amountCents());
                    yield new Decision(null, issuer, billing, null, inter, inter,
                            fees.fee("scheme:ACQUIRER", r.amountCents()), fees.fee("scheme:ISSUER", r.amountCents()));
                }
                long interBilling = fees.fee("interchange:" + funding, billing);
                long interTx = fx.usdCentsToInrPaise(interBilling);
                yield new Decision(null, issuer, billing, rate, interTx, interBilling,
                        fees.fee("scheme:ACQUIRER", r.amountCents()), fees.fee("scheme:ISSUER", billing));
            }
            case CHARGEBACK -> {
                var sale = routedSale(r.acquirerId(), r.rrn());
                if (sale.isEmpty()) {
                    yield Decision.reject("no cleared sale with this reference");
                }
                if (!sender.equals(sale.get().issuerId())) {
                    yield Decision.reject("only the card's issuer can charge it back");
                }
                if (!r.currency().equals(sale.get().currency())) {
                    yield Decision.reject("currency doesn't match the sale");
                }
                if (r.amountCents() > sale.get().amountCents()) {
                    yield Decision.reject("more than the sale");
                }
                String rate = sale.get().conversionRate();
                long billing = FxRates.USD.equals(r.currency()) ? r.amountCents()
                        : (r.billingAmountCents() > 0 && r.billingAmountCents() <= sale.get().billingAmountCents()
                        ? r.billingAmountCents()
                        : resolveBilling(r.amountCents(), sale.get().amountCents(), sale.get().billingAmountCents(), rate));
                yield new Decision(null, sale.get().issuerId(), billing, rate, 0, 0, 0, 0);
            }
            case REPRESENTMENT -> {
                if (!sender.equals(r.acquirerId())) {
                    yield Decision.reject("only the acquirer answers its chargebacks");
                }
                var chargeback = jdbc.sql("""
                        select issuer_id, amount_cents, currency, billing_amount_cents, conversion_rate
                        from clearing_records
                        where type = 'CHARGEBACK' and acquirer_id = ? and rrn = ? and status = 'ROUTED'""")
                        .params(r.acquirerId(), r.rrn()).query(Routed.class).optional();
                if (chargeback.isEmpty()) {
                    yield Decision.reject("no chargeback to answer");
                }
                var cb = chargeback.get();
                long billing = FxRates.USD.equals(r.currency()) ? r.amountCents()
                        : resolveBilling(r.amountCents(), cb.amountCents(), cb.billingAmountCents(), cb.conversionRate());
                yield new Decision(null, cb.issuerId(), billing, cb.conversionRate(), 0, 0, 0, 0);
            }
        };
    }

    private static long resolveBilling(long txCents, long origTxCents, Long origBillingCents, String rate) {
        if (origBillingCents != null && txCents == origTxCents) {
            return origBillingCents;
        }
        return ConversionRate.convert(txCents, rate);
    }

    /** What each member owes or is owed, as of now. Settled at the next cut-off. */
    private void book(Record r, Decision d) {
        String issuer = "member:" + d.issuer();
        long a = r.amountCents();
        if (FxRates.USD.equals(r.currency())) {
            String acquirer = "member:" + r.acquirerId();
            var journal = Ledger.journal("clr:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn(), describe(r.type()) + " " + r.rrn());
            switch (r.type()) {
                case SALE -> journal.move(a - d.interchange() - d.acquirerFee(), acquirer, issuer)
                        .move(d.acquirerFee() + d.issuerFee(), "income:scheme-fees", issuer);
                case CREDIT, CHARGEBACK -> journal.move(a, issuer, acquirer);
                case REPRESENTMENT -> journal.move(a, acquirer, issuer);
            }
            ledger.post(journal);
            return;
        }

        // Cross-border (INR acquirer <-> USD issuer): separate single-currency journals keep every currency balanced.
        String acquirerInr = "member:" + r.acquirerId() + ":INR";
        long billUsd = d.billingAmountCents();
        long[] split = fx.splitBaseAndMarkup(a, billUsd);
        long baseUsd = split[0];
        long markupUsd = split[1];

        var usdJournal = Ledger.journal("clr:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn() + ":usd",
                describe(r.type()) + " " + r.rrn() + " (USD)");
        var inrJournal = Ledger.journal("clr:" + r.type() + ":" + r.acquirerId() + ":" + r.rrn() + ":inr",
                describe(r.type()) + " " + r.rrn() + " (INR)");
        switch (r.type()) {
            case SALE -> {
                usdJournal.move(baseUsd - d.interchangeBilling(), "fx:position:USD", issuer)
                        .move(markupUsd, "income:fx-markup", issuer)
                        .move(d.issuerFee(), "income:scheme-fees", issuer);
                inrJournal.move(a - d.interchange(), acquirerInr, "fx:position:INR")
                        .move(d.acquirerFee(), "income:scheme-fees:INR", acquirerInr);
            }
            case CREDIT, CHARGEBACK -> {
                usdJournal.move(baseUsd, issuer, "fx:position:USD")
                        .move(markupUsd, issuer, "income:fx-markup");
                inrJournal.move(a, "fx:position:INR", acquirerInr);
            }
            case REPRESENTMENT -> {
                usdJournal.move(baseUsd, "fx:position:USD", issuer)
                        .move(markupUsd, "income:fx-markup", issuer);
                inrJournal.move(a, acquirerInr, "fx:position:INR");
            }
        }
        ledger.post(usdJournal);
        ledger.post(inrJournal);
    }

    record Authorised(String issuerId, long amountCents, String currency, Long billingAmountCents, String conversionRate) {}

    record Routed(String issuerId, long amountCents, String currency, long billingAmountCents, String conversionRate) {}

    private Optional<Authorised> approvedAuthorisation(String acquirerId, String rrn) {
        return jdbc.sql("""
                select issuer_id, amount_cents, currency, billing_amount_cents, conversion_rate from authorisations
                where acquirer_id = ? and rrn = ? and response_code = '00' and reversed_at is null and issuer_id is not null
                order by requested_at limit 1""")
                .params(acquirerId, rrn).query(Authorised.class).optional();
    }

    private Optional<Routed> routedSale(String acquirerId, String rrn) {
        return jdbc.sql("""
                select issuer_id, amount_cents, currency, coalesce(billing_amount_cents, amount_cents) as billing_amount_cents, conversion_rate
                from clearing_records
                where type = 'SALE' and acquirer_id = ? and rrn = ? and status = 'ROUTED'""")
                .params(acquirerId, rrn).query(Routed.class).optional();
    }

    private boolean isMember(String id) {
        return jdbc.sql("select count(*) from members where institution_id = ?").param(id).query(Long.class).single() > 0;
    }

    static String describe(Type type) {
        return switch (type) {
            case SALE -> "sale";
            case CREDIT -> "refund";
            case CHARGEBACK -> "chargeback";
            case REPRESENTMENT -> "representment";
        };
    }

    static String formatMoney(long minorUnits, String currency) {
        return FxRates.INR.equals(currency)
                ? String.format("Rs.%d.%02d", minorUnits / 100, minorUnits % 100)
                : dollars(minorUnits);
    }

    static String dollars(long cents) {
        return String.format("$%d.%02d", cents / 100, cents % 100);
    }
}
