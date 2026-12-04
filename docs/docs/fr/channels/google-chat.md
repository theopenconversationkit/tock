---
title: Google Chat
description: "Connecter un bot Tock à Google Chat : configuration, messages pris en charge et boutons de feedback."
---

# Connecteur Google Chat

Le connecteur Google Chat relie un bot à [Google Chat](https://workspace.google.com/products/chat/).

* **Type de connecteur** : `google_chat`
* **Sources et README** : [connector-google-chat](https://github.com/theopenconversationkit/tock/tree/master/bot/connector-google-chat)

## Prérequis

1. Créez une application Google Chat (voir la [documentation Google Chat](https://developers.google.com/workspace/chat)).
   Chaque connecteur a besoin de son propre projet Google Cloud, car les réglages de l'API Chat (avatar, nom, endpoint) sont propres au projet.
2. Accordez les permissions `chat.bots.get` et `chat.bots.update`. En cas d'impersonation de compte de service, le compte
   de service source doit aussi avoir le rôle `roles/iam.serviceAccountTokenCreator` sur le compte de service cible.
3. Dans la [configuration de l'API Google Chat](https://console.cloud.google.com/apis/api/chat.googleapis.com/hangouts-chat),
   renseignez l'URL du connecteur comme URL du endpoint HTTP (par exemple `https://<hôte-du-bot>/io/<namespace>/<bot>/google_chat`),
   et utilisez-la comme audience d'authentification.

## Configuration

Dans _Tock Studio_, créez un connecteur _Google Chat_ dans _Settings > Configurations_ :

| Champ | Description |
|-------|-------------|
| Application base URL | URL publique de base du bot |
| Authentication Audience (Google Chat app connection setting) | L'URL du endpoint HTTP configurée dans Google Cloud |
| Service account email to impersonate | (facultatif) email du compte de service cible ; prioritaire sur les identifiants JSON |
| Service account credential file path | (facultatif) chemin d'un fichier d'identifiants JSON, utilisé à la place du contenu JSON ci-dessous |
| Service account credential json content | Identifiants JSON du compte de service |
| Use condensed footnotes | `1` : sources condensées, `0` : sources détaillées |
| Display sources without URL | `1` : affichées, `0` : masquées |
| Introductory message | (facultatif) message envoyé une seule fois, au début d'une nouvelle conversation |
| Use thread | `1` : le bot répond dans des fils de discussion, `0` (défaut) : il répond directement dans l'espace |
| Sources label | Titre du bloc des sources (défaut : `Sources`) |
| Waiting message | Message affiché pendant la génération de la réponse (défaut : `💭 Thinking...`) |
| Enable feedback buttons | `1` : boutons pouce levé / baissé sur les réponses finales, `0` (défaut) : désactivés |

## Comportement

* **Fils de discussion** : si _Use thread_ est activé, le bot répond dans le fil du message de l'utilisateur, ou démarre un nouveau fil s'il n'y en a pas.
* **Mise en forme** : le Markdown est converti vers la mise en forme simplifiée de Google Chat (gras, italique, code, listes, liens...).
* **Sources** : les sources des réponses RAG sont affichées en notes de bas de page, condensées ou détaillées.
* **Feedback** : s'il est activé, le premier vote est enregistré sur l'action Tock correspondante, puis les boutons sont désactivés.

## Pas de streaming RAG

Le streaming token par token (disponible sur le connecteur web via SSE) **n'est pas supporté** sur Google Chat, car
l'API Google Chat ne propose aucun transport de streaming. Elle n'expose que des appels REST requête/réponse : un
message peut être créé puis modifié avec `spaces.messages.patch`. Simuler un flux impliquerait de patcher en boucle le
même message au fur et à mesure des tokens, ce qui n'est pas viable :

* **Quota d'écriture** : l'API Chat limite les requêtes d'écriture/mise à jour par space (environ 60/minute). Patcher
  au rythme des tokens épuise le quota et les modifications échouent en HTTP 429.
* **Rendu saccadé** : rester sous le quota impose un intervalle d'édition d'environ 1 seconde ou plus, produisant des
  rafales de texte entrecoupées de pauses — pas un flux fluide.
* **Re-rendu du message complet** : chaque patch remplace tout le message, donc le client re-rend toute la bulle à
  chaque fois (scintillement), en plus de la latence HTTP de chaque appel.

Les réponses Google Chat sont donc envoyées en un seul message une fois la réponse RAG complète : le message d'attente
est affiché pendant la génération, puis remplacé par la réponse finale.
