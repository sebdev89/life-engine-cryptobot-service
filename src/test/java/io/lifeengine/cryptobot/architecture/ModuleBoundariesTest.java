package io.lifeengine.cryptobot.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * (TAE phase 1, audit §20/§21) — the boundaries the phase 1 package move is supposed to
 * hold, enforced mechanically instead of by review:
 *
 * <ul>
 *   <li>{@code core} depends on nothing of this service's own code but {@code core} itself
 *       (JDK/Spring/reactor/etc. are untouched by these rules — they only forbid depending on our
 *       own {@code solana}, {@code trading} or the legacy orchestration layer).
 *   <li>{@code solana} (the Solana adapter) never depends on {@code trading} (the vertical).
 *   <li>{@code trading}'s pure domain (risk/strategy/portfolio/advisor) never depends on
 *       {@code solana.tx} (the transaction builder/signer's shape) nor on {@code integration.signer}.
 *   <li>{@code integration.signer.SignerClient} is not called from {@code core}, {@code solana} or
 *       {@code trading} today.
 * </ul>
 *
 * <p><b>What this does not yet check</b>: {@code ExecutionService}, {@code SimulationService},
 * {@code PolicyEngine} and {@code ProposalService} still live in {@code application.controlplane}
 * and still import {@code solana.rpc}/{@code solana.tx}/{@code integration.signer}/{@code
 * integration.validator} directly (audit gap G9) — they are not inside {@code core}. The chain-ports change
 * introduced {@code core.ports} ({@code ChainSimulationPort}/{@code ChainExecutionPort}/{@code
 * ChainObservationPort}/{@code AssetPort}/{@code AnchorPort}, implemented by {@code
 * SolanaChainAdapter}/{@code AnchorService}) but deliberately left these four callers where they
 * are: {@code PolicyEngine} and {@code ProposalService} depend directly on {@code trading.strategy}
 * (e.g. {@code RebalanceLeg}) the same way {@code ActionProposal} does — moving them into {@code
 * core} today would either fail this test for real or need the same kind of documented exception,
 * which is exactly the canonical-intent rewrite (gap G2) owns, not a mechanical ports PR.
 * Wiring {@code ExecutionService}/{@code SimulationService}/{@code AnchorService} onto the new
 * ports without relocating them is future work (proposal: {@code
 * cryptobot-execution-uses-chain-ports.md}); this test's rules do not need to change for that
 * either way — a class either belongs in {@code core} and complies, or it stays out.
 */
class ModuleBoundariesTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.lifeengine.cryptobot");
    }

    /**
     * {@code ActionProposal} is the one documented exception: it still holds {@code
     * RebalanceIntent}/{@code RebalancePlan} (trading.strategy) and {@code RiskReport}
     * (trading.risk) as fields — gap G2 in the audit, "the canonical intent is not wired; the
     * aggregate carries the trading plan directly instead of a generic {@code ExecutionIntent}".
     * (phase 2, already adopted in the plan) is the story that replaces this with the
     * canonical intent; forcing that rewrite here would be exactly the "split with new logic" this
     * mechanical PR is not supposed to do. Every other class in {@code core} is held to the rule
     * with no exception.
     */
    @Test
    void coreDependsOnNothingOfOursButCore() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("io.lifeengine.cryptobot.core..")
                .and().haveNameNotMatching("io\\.lifeengine\\.cryptobot\\.core\\.execution\\.ActionProposal")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "io.lifeengine.cryptobot.solana..",
                        "io.lifeengine.cryptobot.trading..",
                        "io.lifeengine.cryptobot.application..",
                        "io.lifeengine.cryptobot.api..",
                        "io.lifeengine.cryptobot.infrastructure..",
                        "io.lifeengine.cryptobot.integration..",
                        "io.lifeengine.cryptobot.adapters..")
                .because("(audit §21): core is the trusted execution aggregate — it must not know"
                        + " about the Solana adapter, the trading vertical, or the legacy orchestration layer."
                        + " ExecutionService/SimulationService/PolicyEngine/ProposalService are not in core yet"
                        + " (internal ticket moves them, behind the chain ports) for exactly this reason.");
        rule.check(classes);
    }

    @Test
    void solanaAdapterDoesNotDependOnTrading() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("io.lifeengine.cryptobot.solana..")
                .should().dependOnClassesThat().resideInAnyPackage("io.lifeengine.cryptobot.trading..")
                .because("(audit §21): the Solana adapter is a chain-facing implementation detail;"
                        + " it must not know about the trading vertical it never talks to.");
        rule.check(classes);
    }

    @Test
    void tradingDomainDoesNotDependOnTheSigningPath() {
        ArchRule rule = noClasses()
                .that().resideInAnyPackage(
                        "io.lifeengine.cryptobot.trading.risk..",
                        "io.lifeengine.cryptobot.trading.strategy..",
                        "io.lifeengine.cryptobot.trading.portfolio..",
                        "io.lifeengine.cryptobot.trading.advisor..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "io.lifeengine.cryptobot.solana.tx..",
                        "io.lifeengine.cryptobot.core.signing..",
                        "io.lifeengine.cryptobot.integration.signer..")
                .because("(audit §21): the trading vertical proposes a plan; it never touches the"
                        + " transaction bytes, the (future) signing core package, or the signer client.");
        rule.check(classes);
    }

    @Test
    void signerClientIsNotCalledFromCoreSolanaOrTradingYet() {
        ArchRule rule = noClasses()
                .that().resideInAnyPackage(
                        "io.lifeengine.cryptobot.core..",
                        "io.lifeengine.cryptobot.solana..",
                        "io.lifeengine.cryptobot.trading..")
                .and().resideOutsideOfPackage("io.lifeengine.cryptobot.core.signing..")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName("io.lifeengine.cryptobot.integration.signer.SignerClient")
                .because("(audit §21): 'the signer client is reachable only from core.signing'."
                        + " Still nothing in core/solana/trading calls it (ExecutionService, the one caller,"
                        + " is still in application.controlplane, deliberately — core.ports was introduced"
                        + " without relocating it); moving it into core.signing without breaking this rule is"
                        + " future work, tracked with the chain-ports-callers proposal.");
        rule.check(classes);
    }

    /**
     * KAN-1249: the swap path (Jupiter client + preview) can only quote, build and simulate. It must not reach the
     * signer, the signing/transaction-building package, or any RPC call that writes. A future change that needs
     * one of these has to remove this rule on purpose, in review.
     */
    @Test
    void swapPathCannotSignOrBroadcast() {
        ArchRule noSigner = noClasses()
                .that().resideInAnyPackage("io.lifeengine.cryptobot.adapters.jupiter..", "io.lifeengine.cryptobot.application.swap..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "io.lifeengine.cryptobot.integration.signer..",
                        "io.lifeengine.cryptobot.integration.validator..",
                        "io.lifeengine.cryptobot.solana.tx..",
                        "io.lifeengine.cryptobot.core.signing..")
                .because("KAN-1249: a swap preview never signs; it holds no signer client and no keypair.");
        ArchRule noWrites = noClasses()
                .that().resideInAnyPackage("io.lifeengine.cryptobot.adapters.jupiter..", "io.lifeengine.cryptobot.application.swap..")
                .should().callMethodWhere(com.tngtech.archunit.base.DescribedPredicate.describe(
                        "a SolanaRpcClient write (sendTransaction / requestAirdrop)",
                        call -> call.getTargetOwner().getFullName().equals("io.lifeengine.cryptobot.solana.rpc.SolanaRpcClient")
                                && (call.getName().equals("sendTransaction") || call.getName().equals("requestAirdrop"))))
                .because("KAN-1249: the only RPC method on the swap path is simulateTransaction.");
        noSigner.check(classes);
        noWrites.check(classes);
    }

    /**
     * CRYPTO-24: backtesting, paper trading and real execution are three worlds. Research reads prices and writes its own
     * tables; paper trading only simulates; neither can reach a signer, a proposal, a swap or a chain. And the code that
     * can move money never reads a research verdict, so no result can turn into an order by itself.
     */
    @Test
    void researchPaperAndExecutionAreSeparate() {
        String[] money = {"io.lifeengine.cryptobot.integration.signer..", "io.lifeengine.cryptobot.integration.validator..",
            "io.lifeengine.cryptobot.solana..", "io.lifeengine.cryptobot.core.signing..", "io.lifeengine.cryptobot.core.execution..",
            "io.lifeengine.cryptobot.application.controlplane..", "io.lifeengine.cryptobot.application.pilot..",
            "io.lifeengine.cryptobot.application.swap..", "io.lifeengine.cryptobot.adapters.jupiter.."};
        noClasses().that().resideInAnyPackage("io.lifeengine.cryptobot.trading.research..", "io.lifeengine.cryptobot.application.research..",
                        "io.lifeengine.cryptobot.trading.backtest..", "io.lifeengine.cryptobot.application.backtest..",
                        "io.lifeengine.cryptobot.application.paper..")
                .should().dependOnClassesThat().resideInAnyPackage(money)
                .because("CRYPTO-24: a simulation cannot reach anything that signs or moves funds.").check(classes);
        noClasses().that().resideInAnyPackage(money)
                .should().dependOnClassesThat().resideInAnyPackage("io.lifeengine.cryptobot.trading.research..",
                        "io.lifeengine.cryptobot.application.research..", "io.lifeengine.cryptobot.application.paper..")
                .because("CRYPTO-24: a verdict is for a person to read, never an input of the execution path.").check(classes);
        noClasses().that().resideInAPackage("io.lifeengine.cryptobot.application.paper..")
                .should().dependOnClassesThat().resideInAPackage("io.lifeengine.cryptobot.application.research..")
                .because("CRYPTO-24: a study does not start a paper portfolio; a person configures it.").check(classes);
    }

    /**
     * CRYPTO-28: the laboratory, the backtester and paper trading read candles from the exchange client and from nothing
     * else. The classes that can produce a demo price, or bend a real one, are out of their reach.
     */
    @Test
    void theLaboratoryAndPaperTradingCannotReadADemoPrice() {
        ArchRule rule = noClasses()
                .that().resideInAnyPackage(
                        "io.lifeengine.cryptobot.trading.research..",
                        "io.lifeengine.cryptobot.trading.backtest..",
                        "io.lifeengine.cryptobot.application.research..",
                        "io.lifeengine.cryptobot.application.backtest..",
                        "io.lifeengine.cryptobot.application.paper..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.lifeengine.cryptobot.infrastructure.snapshot..",
                        "io.lifeengine.cryptobot.application.chaos..",
                        "io.lifeengine.cryptobot.application.oracle..")
                .orShould().dependOnClassesThat().haveSimpleName("MarketSnapshotProvider")
                .orShould().dependOnClassesThat().haveSimpleName("MarketPrices")
                .because("a result measured on an invented price is worthless, and nothing in it would say so.");
        rule.check(classes);
    }
}
