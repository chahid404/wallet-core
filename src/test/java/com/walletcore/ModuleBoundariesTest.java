package com.walletcore;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

class ModuleBoundariesTest {

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.walletcore");

    @Test
    void modulesRespectDeclaredDependencies() {
        ApplicationModules.of(WalletCoreApplication.class).verify();
    }

    @Test
    void domainDependsOnNoFrameworkAndNoOtherLayer() {
        noClasses().that().resideInAPackage("..domain..").and().doNotHaveSimpleName("package-info")
                .should().dependOnClassesThat()
                .resideInAnyPackage("org.springframework..", "..application..", "..infrastructure..")
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void infrastructureDoesNotDependOnApplication() {
        noClasses().that().resideInAPackage("..infrastructure..")
                .should().dependOnClassesThat().resideInAPackage("..application..")
                .check(PRODUCTION_CLASSES);
    }
}
