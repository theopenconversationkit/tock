---
title: Changelog
description: "The main changes of each Tock release."
---

# Changelog

This page lists the main changes of each Tock release.
The complete list of changes (pull requests, contributors) is available in the
[GitHub releases](https://github.com/theopenconversationkit/tock/releases).

Tock versions follow the `YY.M.patch` scheme: `26.3.x` is the release line started in March 2026.
Artifacts are published on [Maven Central](https://central.sonatype.com/namespace/ai.tock) under the `ai.tock` group.

## 26.9.4 (unreleased)

* Connectors: the callbacks of Alcmeon and iAdvize change, and the connector routes answer 504 after a configurable
  timeout (see [Upgrade](../operate/upgrade.md#2694))

## 26.9.2 (2026-11-30)

* _Tock Studio_:
    * Test screen: option to save the sentences in the _Inbox_
    * Analytics charts: "select all" option in the series selector
    * RAG settings: the index is chosen among the existing vector store indexes
    * OIDC login: configurable scopes; Keycloak users only get the roles listed in their token
    * Fixes: entity annotation selection, _Inbox_ sentence saved while the intent created from it is being saved
* Bot engine: the user can restart a conversation; a step with children switches to its target intent
* Kotlin compiler: the stories are compiled with the K2 entry point (`K2JVMCompiler`)
* NLP: reading a `CustomValueWrapper` is fixed; only the classes registered with
  `ValueResolverRepository.registerCustomValueType` are read, the other values are ignored. A model is reloaded at
  its last version after a build
* Gen AI: chunk and index metadata, oversized chunks truncated before the generation
* Mongo: the mapping moves to Jackson 3 (kmongo-dsl), the rest of Tock stays on Jackson 2; an extension that provides
  a Jackson 2 module with `JacksonModuleServiceLoader` must now implement `Jackson2ModuleServiceLoader`
* Connectors:
    * iAdvize: the secret token and the expected signature are no longer logged when a signature is invalid
    * WhatsApp Cloud: each connector serves the template creation under `<path>/create_template`;
      `/create_template` is deprecated
    * Slack: the values of an outgoing webhook that contain encoded `&` or `=` are kept whole
* i18n: the labels with non-numeric arguments, such as `{tenant_name}`, no longer fail

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.2).

## 26.9.1 (2026-11-02)

* Removed connectors: Alexa, Google Assistant, Twitter, Apple Business Chat and Rocket.Chat,
  and the Chatbase analytics module (see [Upgrade](../operate/upgrade.md#2691))
* _Tock Studio_: the _Alexa Export_ advanced option is removed
* Teams: request timeout set by the new `tock_teams_request_timeout_ms` property
* Web connector: the events missed by an SSE client are queued again correctly
* Security updates of the dependencies (Angular, LangChain)

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.1).

## 26.9.0 (2026-09-29)

* Java 21 is now the minimum version
* New `tock-bom` artifact, to align the versions of the Tock dependencies (see [Kotlin bot](../develop/kotlin-bot.md))
* Gen AI:
    * [AWS Bedrock](../gen-ai/providers/llm-embedding.md#aws-bedrock) support (LLM, embeddings, guardrails, reranking),
      see [RAG on AWS](../getting-started/rag-aws.md)
    * [Vector store inspection](../gen-ai/vector-store-inspection.md) tool
    * Indexing tool fixes, SQL schema for the PGVector hybrid search
* _Tock Studio_: bot [dashboard](../studio/dashboard.md), trimmed RAG form values
* Google Chat: feedback buttons
* WhatsApp: users identified by their Business-Scoped User ID (BSUID)

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.0).

## 26.3.4 (2026-09-01)

* _Tock Studio_:
    * Upgrade to Angular 21
    * Configurable environment banner
    * CSV import / export of datasets
    * FAQ import
* Gen AI: custom source labels in RAG answers, waiting message parameter
* Web connector: routing context properties, frontend locale update check
* Bot engine: new user data redaction mechanism

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.4).

## 26.3.3 (2026-07-03)

* Gen AI:
    * Multi-query retriever for RAG
    * Business glossary, covered topics and excluded topics in the RAG prompt context
* Bot engine: `transientContext` argument for `pushNotification`
* WhatsApp: WhatsApp Cloud API webhook model fixes

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.3).

## 26.3.2 (2026-05-22)

* _Tock Studio_:
    * Datasets: create an evaluation from a dataset, delete runs, import / export, RAG debug view
    * Dialogs: search by RAG response status
    * Namespace labels
    * "New sentence" section UX improvements in _Language Understanding_
* Gen AI:
    * LLM reasoning effort setting
    * Fault-tolerant document compressor
    * Langfuse trace name for the Playground
* Bot engine: coroutine-based checked `pushNotification`
* Security: externalized Vert.x session timeout, logout fix for `PropertyBasedAuthProvider`

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.2).

## 26.3.1 (2026-03-27)

* Fix: _Tock Studio_ not reachable with Vert.x 5.0.8

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.1).

## 26.3.0 (2026-03-24)

* Gen AI:
    * Structured LLM response and RAG metrics
    * Evaluation samples (API and _Tock Studio_ screens) and datasets
    * Chunk metadata and title fallback for RAG sources
* Google Chat: Google Workspace Add-on support
* Dependency upgrades

See the [release notes](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.0).

## Previous releases

See the [GitHub releases](https://github.com/theopenconversationkit/tock/releases).
