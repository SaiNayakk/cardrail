package app.cardrail.host;

import app.cardrail.acquirer.AcquirerApplication;
import app.cardrail.closedloop.MeridianApplication;
import app.cardrail.demoshop.DemoShopApplication;
import app.cardrail.gateway.GatewayApplication;
import app.cardrail.issuer.IssuerApplication;
import app.cardrail.network.NetworkApplication;
import app.cardrail.trace.TraceApplication;
import app.cardrail.vault.VaultApplication;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Runs a group of services in one JVM, each in its own Spring context with its own config, port and schema
 * (docs/decisions.md, ADR-005). Which group comes from the first argument:
 *
 * <ul>
 *   <li>{@code acquiring}: the acquirer, the vault, the gateway, and the demo shop that pays through it</li>
 *   <li>{@code network}: the trace service, Railnet, and Meridian (the closed loop; ADR-005 accepts the shared JVM)</li>
 *   <li>{@code issuing}: Kestrel Bank</li>
 *   <li>{@code cell}: all of them, as the other cell's standby</li>
 * </ul>
 *
 * The live cells split by institution instead (ADR-015): {@code banks} (Kestrel Bank and Meridian) runs on the phone,
 * {@code rails} (everything between the merchant and the banks) on the laptop.
 *
 * Services start in dependency order, but none needs another to be up: links connect when first used.
 */
public final class Host {

    private static final Logger log = LoggerFactory.getLogger(Host.class);

    static final Map<String, List<Supplier<SpringApplicationBuilder>>> GROUPS = Map.of(
            "issuing", List.of(IssuerApplication::builder),
            "network", List.of(TraceApplication::builder, NetworkApplication::builder, MeridianApplication::builder),
            "acquiring", List.of(AcquirerApplication::builder, VaultApplication::builder, GatewayApplication::builder,
                    DemoShopApplication::builder),
            "banks", List.of(IssuerApplication::builder, MeridianApplication::builder),
            "rails", List.of(TraceApplication::builder, NetworkApplication::builder, AcquirerApplication::builder,
                    VaultApplication::builder, GatewayApplication::builder, DemoShopApplication::builder),
            "cell", List.of(TraceApplication::builder, IssuerApplication::builder, NetworkApplication::builder, MeridianApplication::builder,
                    AcquirerApplication::builder, VaultApplication::builder, GatewayApplication::builder,
                    DemoShopApplication::builder));

    private Host() {
    }

    public static void main(String[] args) {
        String group = args.length > 0 ? args[0] : System.getenv().getOrDefault("CARDRAIL_HOST", "");
        if (List.of("migrate", "replicate", "promote", "rejoin", "release", "resume").contains(group)) {
            System.exit(admin(group));
        }
        List<String> rest = new ArrayList<>(Arrays.asList(args.length > 0 ? Arrays.copyOfRange(args, 1, args.length) : args));
        if ("cds".equals(group)) {
            cdsWarmup(rest.toArray(String[]::new));
            return;
        }
        if (!GROUPS.containsKey(group)) {
            System.err.println("Usage: java -jar cardrail-host.jar <acquiring|network|issuing|banks|rails|cell|migrate|replicate|promote|rejoin|release|resume|cds>");
            System.exit(2);
        }
        try {
            if (!"true".equals(System.getenv("CARDRAIL_WATCH"))) {
                List<ConfigurableApplicationContext> started = start(group, rest.toArray(String[]::new));
                if (Boolean.getBoolean("cardrail.exit-after-start")) {
                    started.forEach(ConfigurableApplicationContext::close);
                    System.exit(0);
                }
                return;
            }
            // A live cell: what it runs depends on whether it holds the other's half, or the other holds its own
            CellWatch watch = new CellWatch(System.getenv());
            watch.checkBeforeStart();
            String running = watch.groupFor(group);
            if (running.equals("fenced")) {
                watch.start(running);
                Thread.currentThread().join();
            }
            if (running.equals("cell")) {
                rest.addAll(localAddresses(System.getenv()));
            }
            start(running, rest.toArray(String[]::new));
            watch.start(running);
        } catch (Exception e) {
            log.error("The {} host couldn't start; exiting so it gets restarted", group, e);
            System.exit(1);
        }
    }

    /**
     * Holding the other cell's half, every address that pointed at it points here instead. Arguments outrank the
     * environment, so each setting naming the other cell's address is given again with this one's.
     */
    static List<String> localAddresses(Map<String, String> env) {
        String peer = env.getOrDefault("CARDRAIL_PEER_LAN", "");
        if (peer.isBlank()) {
            return List.of();
        }
        return env.entrySet().stream()
                .filter(e -> !e.getKey().startsWith("CARDRAIL_") && e.getValue().contains(peer))
                .map(e -> "--" + e.getKey() + "=" + e.getValue().replace(peer, "127.0.0.1"))
                .sorted()
                .toList();
    }

    /** One of a live cell's database commands (CellAdmin); 0 when it worked. */
    static int admin(String command) {
        try {
            CellAdmin admin = new CellAdmin(System.getenv());
            switch (command) {
                case "migrate" -> admin.migrate();
                case "replicate" -> {
                    if (!admin.replicate()) {
                        return 2;
                    }
                }
                case "rejoin" -> admin.rejoin();
                case "release" -> admin.release();
                case "resume" -> {
                    if (!admin.resume()) {
                        return 2;
                    }
                }
                default -> admin.promote();
            }
            return 0;
        } catch (Exception e) {
            log.error("{} failed", command, e);
            return 1;
        }
    }

    public static List<ConfigurableApplicationContext> start(String group, String... args) {
        long hostStart = System.nanoTime();
        List<ConfigurableApplicationContext> started = new ArrayList<>();
        for (Supplier<SpringApplicationBuilder> service : GROUPS.get(group)) {
            long t0 = System.nanoTime();
            ConfigurableApplicationContext ctx = service.get().properties("cardrail.host=" + group).run(args);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            String name = ctx.getEnvironment().getProperty("spring.application.name", "service");
            log.info("Started {} context in {} ms", name, ms);
            started.add(ctx);
        }
        long totalMs = (System.nanoTime() - hostStart) / 1_000_000L;
        log.info("The {} host is up: {} services in one JVM ({} ms)", group, started.size(), totalMs);
        return started;
    }

    /** Boots the DB-free service up to context refresh so {@code -XX:ArchiveClassesAtExit} captures shared classes. */
    static void cdsWarmup(String... args) {
        ClassLoader cl = Host.class.getClassLoader();
        for (String name : List.of(
                "com.zaxxer.hikari.HikariDataSource",
                "org.flywaydb.core.Flyway",
                "org.postgresql.Driver",
                "org.springframework.jdbc.core.simple.JdbcClient",
                "app.cardrail.issuer.IssuerApplication",
                "app.cardrail.network.NetworkApplication",
                "app.cardrail.acquirer.AcquirerApplication",
                "app.cardrail.gateway.GatewayApplication",
                "app.cardrail.vault.VaultApplication",
                "app.cardrail.trace.TraceApplication",
                "app.cardrail.closedloop.MeridianApplication")) {
            try {
                Class.forName(name, false, cl);
            } catch (ClassNotFoundException ignored) {
            }
        }
        String previous = System.getProperty("spring.context.exit");
        System.setProperty("spring.context.exit", "onRefresh");
        try {
            List<String> warmupArgs = new ArrayList<>();
            warmupArgs.add("--server.address=127.0.0.1");
            warmupArgs.add("--server.port=0");
            warmupArgs.add("--cardrail.internal-key=cds-training-key-16bytes");
            warmupArgs.addAll(Arrays.asList(args));
            DemoShopApplication.builder()
                    .properties("cardrail.host=cds")
                    .run(warmupArgs.toArray(String[]::new));
        } finally {
            if (previous == null) {
                System.clearProperty("spring.context.exit");
            } else {
                System.setProperty("spring.context.exit", previous);
            }
        }
    }
}
