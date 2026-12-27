---
title: Changelog
description: "Les principales évolutions de chaque version de Tock."
---

# Changelog

Cette page liste les principales évolutions de chaque version de Tock.
La liste complète des changements (pull requests, contributeurs) est disponible dans les
[releases GitHub](https://github.com/theopenconversationkit/tock/releases).

Les versions de Tock suivent le schéma `AA.M.correctif` : `26.3.x` est la ligne de versions démarrée en mars 2026.
Les artefacts sont publiés sur [Maven Central](https://central.sonatype.com/namespace/ai.tock) sous le groupe `ai.tock`.

## 26.9.4 (non publiée)

* Connecteurs : les callbacks d'Alcmeon et d'iAdvize changent, et les routes des connecteurs répondent 504 après un
  délai configurable (voir [Mise à jour](../operate/upgrade.md#2694))

## 26.9.2 (2026-11-30)

* _Tock Studio_ :
    * Écran de test : option pour enregistrer les phrases dans l'_Inbox_
    * Graphiques d'analytics : option « tout sélectionner » dans le sélecteur de séries
    * Réglages RAG : l'index est choisi parmi les index existants de la base vectorielle
    * Connexion OIDC : scopes configurables ; les utilisateurs Keycloak n'ont plus que les rôles listés dans leur jeton
    * Corrections : sélection lors de l'annotation d'une entité, phrase de l'_Inbox_ enregistrée pendant
      l'enregistrement de l'intention créée à partir d'elle
* Moteur de bot : l'utilisateur peut recommencer une conversation ; une étape qui a des enfants bascule vers son
  intention cible
* Compilateur Kotlin : les stories sont compilées avec le point d'entrée K2 (`K2JVMCompiler`)
* NLP : la relecture de `CustomValueWrapper` est corrigée ; seules les classes déclarées avec
  `ValueResolverRepository.registerCustomValueType` sont lues, les autres valeurs sont ignorées. Un modèle est
  rechargé dans sa dernière version après une construction
* Gen AI : métadonnées des chunks et des index, chunks trop longs tronqués avant la génération
* Mongo : le mapping passe à Jackson 3 (kmongo-dsl), le reste de Tock reste en Jackson 2 ; une extension qui fournit
  un module Jackson 2 via `JacksonModuleServiceLoader` doit désormais implémenter `Jackson2ModuleServiceLoader`
* Connecteurs :
    * iAdvize : le jeton secret et la signature attendue ne sont plus journalisés quand une signature est invalide
    * WhatsApp Cloud : chaque connecteur sert la création de templates sous `<path>/create_template` ;
      `/create_template` est déprécié
    * Slack : les valeurs d'un webhook sortant qui contiennent un `&` ou un `=` encodé sont conservées entières
* i18n : les libellés avec des arguments non numériques, comme `{tenant_name}`, ne font plus échouer la traduction

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.2).

## 26.9.1 (2026-11-02)

* Connecteurs retirés : Alexa, Google Assistant, Twitter, Apple Business Chat et Rocket.Chat,
  ainsi que le module d'analytics Chatbase (voir [Mise à jour](../operate/upgrade.md#2691))
* _Tock Studio_ : l'option avancée _Alexa Export_ est retirée
* Teams : délai des appels défini par la nouvelle propriété `tock_teams_request_timeout_ms`
* Connecteur Web : les événements manqués par un client SSE sont de nouveau mis en file correctement
* Mises à jour de sécurité des dépendances (Angular, LangChain)

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.1).

## 26.9.0 (2026-09-29)

* Java 21 est désormais la version minimale
* Nouvel artefact `tock-bom`, pour aligner les versions des dépendances Tock (voir [Bot Kotlin](../develop/kotlin-bot.md))
* Gen AI :
    * Prise en charge d'[AWS Bedrock](../gen-ai/providers/llm-embedding.md#aws-bedrock) (LLM, embeddings, guardrails, reranking),
      voir [RAG sur AWS](../getting-started/rag-aws.md)
    * Outil d'[inspection de la base vectorielle](../gen-ai/vector-store-inspection.md)
    * Corrections de l'outil d'indexation, schéma SQL pour la recherche hybride PGVector
* _Tock Studio_ : [tableau de bord](../studio/dashboard.md) du bot, valeurs du formulaire RAG nettoyées des espaces
* Google Chat : boutons de feedback
* WhatsApp : utilisateurs identifiés par leur Business-Scoped User ID (BSUID)

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.9.0).

## 26.3.4 (2026-09-01)

* _Tock Studio_ :
    * Passage à Angular 21
    * Bandeau d'environnement configurable
    * Import / export CSV des datasets
    * Import de FAQ
* Gen AI : libellés de sources personnalisés dans les réponses RAG, paramètre de message d'attente
* Connecteur Web : propriétés du contexte de routage, vérification de la mise à jour de la langue du front
* Moteur : nouveau mécanisme de suppression des données utilisateur

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.4).

## 26.3.3 (2026-07-03)

* Gen AI :
    * Multi-query retriever pour le RAG
    * Glossaire métier, thèmes couverts et thèmes exclus dans le contexte du prompt RAG
* Moteur : argument `transientContext` pour `pushNotification`
* WhatsApp : corrections du modèle de webhook de l'API WhatsApp Cloud

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.3).

## 26.3.2 (2026-05-22)

* _Tock Studio_ :
    * Datasets : création d'une évaluation depuis un dataset, suppression d'exécutions, import / export, vue de debug RAG
    * Dialogues : recherche par statut de réponse RAG
    * Libellés de namespaces
    * Amélioration de l'ergonomie de la section « New sentence » de _Language Understanding_
* Gen AI :
    * Réglage de l'effort de raisonnement des LLM
    * Compresseur de documents tolérant aux pannes
    * Nom de trace Langfuse pour le Playground
* Moteur : `pushNotification` vérifiée, à base de coroutines
* Sécurité : délai d'expiration de session Vert.x externalisé, correction de la déconnexion avec `PropertyBasedAuthProvider`

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.2).

## 26.3.1 (2026-03-27)

* Correction : _Tock Studio_ inaccessible avec Vert.x 5.0.8

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.1).

## 26.3.0 (2026-03-24)

* Gen AI :
    * Réponse structurée du LLM et métriques RAG
    * Échantillons d'évaluation (API et écrans de _Tock Studio_) et datasets
    * Métadonnées des chunks et titre de repli pour les sources RAG
* Google Chat : prise en charge des Google Workspace Add-ons
* Mises à jour de dépendances

Voir les [notes de version](https://github.com/theopenconversationkit/tock/releases/tag/tock-26.3.0).

## Versions précédentes

Voir les [releases GitHub](https://github.com/theopenconversationkit/tock/releases).
