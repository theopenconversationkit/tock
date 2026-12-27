---
title: Upgrading Tock
description: "Upgrade a Tock platform and its bots to a new version, and the changes that require an action."
---

# Upgrading Tock

This page describes how to upgrade a Tock platform and the bots that use it to a new version,
and lists the changes that require an action.

## Procedure

1. Read the [changelog](../project/changelog.md) and the [GitHub release notes](https://github.com/theopenconversationkit/tock/releases)
   of every version between your current version and the target version, and the [version notes](#version-notes) below.
2. Back up the MongoDB databases, for instance with
   [`mongodump`](https://www.mongodb.com/docs/database-tools/mongodump/), and the vector store if you use the RAG.
3. Upgrade all the components of the platform to the same version: `bot_admin`, `nlp_api`, `build_worker`,
   `bot_api`, `kotlin_compiler`, `duckling_bot`, and the Gen AI orchestrator. With the
   [`tock-docker`](https://github.com/theopenconversationkit/tock-docker) descriptors, set the `TAG` variable
   to the new version.
4. Upgrade the Tock dependencies of your bots to the same version (see [Integrated bot](../develop/kotlin-bot.md)
   and [Bot API](../develop/bot-api.md)).
5. Restart the components, then check their [healthchecks](supervision.md#healthchecks) and the logs.
6. In _Tock Studio_, check the answers of the bot in _Test_ > _Test_, and the model builds in
   _Model Quality_ > _Model Builds_.

The components and the bots of a platform must use the same version: mixing versions is not supported.

The MongoDB indexes, and the data migrations when there are any, are applied by the components at startup:
no migration script needs to be run, unless stated in the version notes.

## Version notes

### 26.9.4

**Connector callbacks of Alcmeon and iAdvize.** These connectors now answer through routes that do not depend on
Vert.x, so a story that reads `connectorData.callback` gets a different object:

* Alcmeon: the callback is an `AlcmeonHttpConnectorCallback`, no longer an `AlcmeonConnectorCallback` (still used
  by the Vert.x routes). Cast it to the `AlcmeonCallback` interface, which both implement, to read `backend` or to
  add actions.
* iAdvize: `IadvizeConnectorCallback.context` (the Vert.x `RoutingContext`) is now nullable, and null on the new
  routes: use `request` (the `IadvizeRequest`) instead. A bot compiled against an earlier version still starts, but
  fails at runtime with a `NullPointerException` where it reads `context`: recompile it.

**Response timeouts.** The routes of the Web, OpenAI, Alcmeon, REST and iAdvize connectors no longer wait for the
bot without limit: past 300 seconds without an answer (or, for a streamed answer, without its first event), they
answer `504 Gateway Timeout`. Set the timeout with `tock_web_response_timeout_seconds`,
`tock_openai_response_timeout_seconds`, `tock_alcmeon_response_timeout_seconds`, `tock_rest_response_timeout_seconds`
and `tock_iadvize_response_timeout_seconds`. The streams that start with the request, as before, have no timeout: the
direct server-sent events of the Web connector (`<path>/sse/direct`) and the streamed chat completions of the OpenAI
connector.

### 26.9.1

**Removed connectors.** The connectors for Alexa (`connector-alexa`), Google Assistant (`connector-ga`), Twitter
(`connector-twitter`), Apple Business Chat (`connector-businesschat`) and Rocket.Chat (`connector-rocketchat`), whose
platforms were shut down or are no longer used, are no longer provided. Remove their configurations in
_Settings_ > _Configurations_, and their dependencies from your bots.

**Removed module.** The Chatbase analytics module (`tock-analytics-chatbase`), whose service was shut down,
is no longer provided: remove its dependency from your bots.

**Renamed property.** The timeout of the calls to the Bot Framework API of the Teams connector is now set by
`tock_teams_request_timeout_ms`. The former `tock_whatsapp_request_timeout_ms` property is still read when the new
one is not set.

**Removed option.** The _Alexa Export_ option of the application advanced options has been removed from _Tock Studio_.

### 26.9.0

**Java 21.** Tock is now built for Java 21: the bots and the platform need a Java 21 (or later) runtime, and
the Kotlin bots must target the JVM 21 (`kotlin.compiler.jvmTarget`).

**Bill of materials.** The new `tock-bom` artifact aligns the versions of the Tock dependencies in your bots
(see [Aligning dependency versions](../develop/kotlin-bot.md#aligning-dependency-versions-with-the-tock-bom)).

### 26.3.0

**The RAG answers must be a structured JSON object.** The _Question answering_ prompt of every bot, in
_Gen AI_ > _Rag settings_, must be updated before deploying this version, otherwise the bot can no longer
answer with the RAG. See the [RAG prompt](../gen-ai/rag-prompt.md) documentation, which describes the expected
[JSON output](../gen-ai/rag-prompt-reference.md#json-output-schema) and provides prompt examples.

### 25.10.0

**The Kotlin client of the _Bot API_ uses coroutines.** The `send` and `end` functions of `ClientBus` are now
`suspend` functions: code that calls them outside of a story handler must be adapted.
