[English](./README.md) | [中文](./README_zh_CN.md)
# OriginLang

Java 是一种面向对象、跨平台的编程语言，广泛用于企业级后端与大型系统开发。

GitHub: https://github.com/openjdk/jdk

Enterprise-grade Java foundation codebase.

## Overview

OriginLang is a modular Java base project for enterprise applications. It provides reusable foundational capabilities and components to accelerate backend and admin system development.

## Tech Stack

- Spring Boot 4.x
- Hibernate 7.x
- QueryDSL (OpenFeign)

## 功能矩阵

| 功能 | 目录 | 主要依赖 |
| --- | --- | --- |
| Markdown 解析与 AI 工具 | `markdown/` | [Jackson](https://github.com/FasterXML/jackson-databind) 2.17.2 |
| JSON 解析 / 序列化 / JSON Pointer | `json/` | [Jackson](https://github.com/FasterXML/jackson-databind) 2.17.2 |
| 种子骨架（零依赖） | `seed/` | 无（JDK 标准库） |

## Module Guide

This repository is a Maven multi-module codebase. New functionality should be placed in the lowest reusable layer instead of keeping shared logic inside runnable applications.

### Layer Overview

- Version and build governance: centralizes dependency versions, plugins, and release profiles.
- Foundation layer: reusable capabilities not tied to business logic.
- Framework integration layer: shared Web and data-access abstractions.
- Capability extension layer: modular integrations such as Redis, MongoDB, MinIO, Elasticsearch, Neo4j, Quartz, and AI.
- Application and composition layer: reusable RBAC capability modules plus the authorization server entry point.

### Reactor Modules

The following modules are part of the root reactor build:

| Module | Role | Description |
| --- | --- | --- |
| `originlang-dependencies` | Version governance | Manages BOMs, external dependency versions, and repository settings. |
| `originlang-parent` | Build governance | Manages plugins, compiler settings, test conventions, and release profiles. |
| `originlang-base-lib` | Foundation library | Shared utilities, base types, IDs, enums, and exceptions independent of Spring. |
| `originlang-base-spring-boot` | Foundation auto-config | Base Spring Boot starter and shared auto-configuration entry points. |
| `originlang-webmvc` | Web MVC integration | Shared capabilities for Servlet / Spring Web MVC applications. |
| `originlang-webflux` | WebFlux integration | Shared capabilities for reactive / Spring WebFlux applications. |
| `originlang-data-jpa` | JPA data layer | JPA/Hibernate base abstractions, entities, repositories, and data access extensions. |
| `originlang-data-r2dbc` | R2DBC data layer | Reactive data abstractions and R2DBC extensions. |
| `originlang-redis` | Capability extension | Redis integration module. |
| `originlang-mongodb` | Capability extension | MongoDB integration module. |
| `originlang-elasticsearch` | Capability extension | Elasticsearch integration module. |
| `originlang-neo4j` | Capability extension | Neo4j graph database integration module. |
| `originlang-minio` | Capability extension | MinIO object storage integration module. |
| `originlang-quartz` | Capability extension | Quartz scheduler integration module. |
| `originlang-ai` | Capability extension | AI-related capabilities and Spring AI integrations. |
| `originlang-auth-resource` | Security resource module | Resource-server-side authentication and authorization capabilities. |
| `originlang-authorization-server` | Security auth server module | OAuth2 / authorization server capabilities and account flows. |
| `originlang-admin-webmvc` | RBAC capability module (MVC) | Shared Servlet/WebMVC + JPA RBAC tables, repositories, controllers, and auto-configuration. |
| `originlang-admin-webflux` | RBAC capability module (WebFlux) | Shared Reactive/WebFlux + R2DBC RBAC tables, repositories, controllers, and auto-configuration. |

### Standalone Modules

The following modules are standalone Maven modules (not part of the root reactor):

| Module | Role | Description |
| --- | --- | --- |
| `markdown` | Standalone Maven module | Markdown backend (`MarkdownKit`). |
| `sqlite` | Standalone Maven module | SQLite wrapper (`SqliteDatabase`) based on [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc) with embedded official SQLite 3.55.0. |
| `seed` | Standalone Maven module | Dependency-free minimal seed skeleton (`SeedKit`). |

### Placement Guidelines

- New generic code: prefer `originlang-base-lib`.
- New starters or auto-configurations: prefer `originlang-base-spring-boot` or a dedicated capability module.
- New Servlet web capability: prefer `originlang-webmvc`.
- New reactive web capability: prefer `originlang-webflux`.
- New shared JPA capability: prefer `originlang-data-jpa`.
- New shared reactive data capability: prefer `originlang-data-r2dbc`.
- New security resource-server behavior: prefer `originlang-auth-resource`.
- New OAuth2 / login / register flow: prefer `originlang-authorization-server`.
- New Servlet/JPA RBAC behavior: prefer `originlang-admin-webmvc`.
- New Reactive/R2DBC RBAC behavior: prefer `originlang-admin-webflux`.
- New runnable authorization-server behavior: prefer `originlang-authorization-server`.

## Build

```bash
mvn clean install "-Dmaven.test.skip=true"
```

Standalone modules:

```bash
cd markdown && mvn test
cd sqlite && mvn test
cd seed && mvn -DskipTests package && javac -cp target/classes -d target/test-classes test/SeedTest.java && java -cp target/classes:target/test-classes dev.originlang.seed.SeedTest
```

## Developer Commands

```bash
# Fast local build (skip publish, tests, GPG, and Javadoc)
mvn clean install -DskipPublish -DskipTests -Dgpg.skip=true -DskipJavadoc

# Standard local build
mvn clean install

# Deploy to Maven Central
mvn -Pcentral deploy

# Deploy to GitHub Packages
mvn -Pgithub deploy

# Alternative deploy command
# mvn clean deploy --settings .github/settings.xml
```

## Bazel

本仓库保留原生包管理与构建，同时作为 Bazel 模块 `originlang_java`。
Bazel 只编排原生命令，不接管依赖图。

```bash
bazel build //:build
bazel build //:test
```

原生构建：根工程 `mvn clean install`；markdown：`cd markdown && mvn test`；json：`cd json && mvn test`；sqlite：`cd sqlite && mvn test`；seed：`cd seed && mvn -DskipTests package`。
Bazel 入口封装独立的 markdown、json、sqlite、seed 模块（`bazel build //:markdown`、`bazel build //:json`、`bazel build //:sqlite`、`bazel build //:seed`）；Spring 多模块继续走 Maven。
