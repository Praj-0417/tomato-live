package com.tomato.live.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/**
 * Module boundaries (ADR 0001) enforced by the build. Allowed direction, roughly:
 * support → {dispatch, payment, location} → {tracking} → {order, rider} → {auth, common}.
 * The order module publishes OrderEvents; dispatch and tracking listen.
 */
class ArchitectureTest {

    static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.tomato.live");

    static final ArchRule NO_CYCLES = slices().matching("com.tomato.live.(*)..").should().beFreeOfCycles();

    static final ArchRule ORDER_DOES_NOT_KNOW_DISPATCH_OR_TRACKING = noClasses()
            .that().resideInAPackage("com.tomato.live.order..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.tomato.live.dispatch..", "com.tomato.live.tracking..",
                    "com.tomato.live.location..", "com.tomato.live.payment..");

    static final ArchRule RIDER_STATE_IS_A_LEAF = noClasses()
            .that().resideInAPackage("com.tomato.live.rider..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.tomato.live.order..", "com.tomato.live.dispatch..",
                    "com.tomato.live.location..", "com.tomato.live.tracking..");

    static final ArchRule SUPPORT_IS_NOT_A_DEPENDENCY = noClasses()
            .that().resideOutsideOfPackage("com.tomato.live.support..")
            .should().dependOnClassesThat().resideInAPackage("com.tomato.live.support..");

    @Test
    void modulesAreFreeOfCycles() {
        NO_CYCLES.check(CLASSES);
    }

    @Test
    void orderModuleOnlyPublishesEvents() {
        ORDER_DOES_NOT_KNOW_DISPATCH_OR_TRACKING.check(CLASSES);
    }

    @Test
    void riderStateDependsOnNoFeatureModule() {
        RIDER_STATE_IS_A_LEAF.check(CLASSES);
    }

    @Test
    void nothingDependsOnSupport() {
        SUPPORT_IS_NOT_A_DEPENDENCY.check(CLASSES);
    }
}
