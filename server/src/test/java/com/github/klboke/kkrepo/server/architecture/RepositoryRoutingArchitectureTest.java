package com.github.klboke.kkrepo.server.architecture;

import static com.github.klboke.kkrepo.server.architecture.ProjectClasses.ALL_PROJECT_CLASSES;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

class RepositoryRoutingArchitectureTest {
  @Test
  void repositoryProtocolControllerDependsOnlyOnTheRoutingBoundary() {
    ArchRule rule = classes()
        .that().haveFullyQualifiedName(RepositoryProtocolController.class.getName())
        .should().onlyDependOnClassesThat().resideInAnyPackage(
            "java..",
            "jakarta.servlet..",
            "org.springframework..",
            "com.github.klboke.kkrepo.server",
            "com.github.klboke.kkrepo.server.routing");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void protocolRuntimeServicesDoNotReferenceTheRoutingLayer() {
    ArchRule rule = noClasses()
        .that().resideInAnyPackage(
            "..server.alpine..",
            "..server.ansible..",
            "..server.apt..",
            "..server.cargo..",
            "..server.composer..",
            "..server.conda..",
            "..server.conan..",
            "..server.docker..",
            "..server.gitlfs..",
            "..server.goartifact..",
            "..server.helm..",
            "..server.huggingface..",
            "..server.maven..",
            "..server.npm..",
            "..server.nuget..",
            "..server.pub..",
            "..server.pypi..",
            "..server.r..",
            "..server.raw..",
            "..server.rubygems..",
            "..server.swift..",
            "..server.terraform..",
            "..server.yum..")
        .should().dependOnClassesThat().resideInAnyPackage("..server.routing..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void protocolModulesDoNotReferenceTheServerModule() {
    ArchRule rule = noClasses()
        .that().resideInAnyPackage("..protocol..")
        .should().dependOnClassesThat().resideInAnyPackage("..server..");

    rule.check(ALL_PROJECT_CLASSES);
  }

  @Test
  void routeHandlersStayInsideTheRoutingLayer() {
    ArchRule rule = classes()
        .that().implement(RepositoryProtocolHandler.class)
        .should().resideInAPackage("..server.routing..");

    rule.check(ALL_PROJECT_CLASSES);
  }
}
