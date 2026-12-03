# Tock Teams Connector

This connector allows you to talk with a bot in Teams, the Microsoft solution for chat, using the [Microsoft REST API](https://docs.microsoft.com/en-us/azure/bot-service/rest-api/bot-framework-rest-connector-api-reference?view=azure-bot-service-4.0)


## Create your bot
See the [Tock documentation](https://doc.tock.ai/tock/master/channels/teams.html)

The Microsoft library used is [Microsoft Bot Framework Connector for Java](https://github.com/microsoft/botbuilder-java/tree/master/libraries/bot-connector)

### Available Cards

When using the connector teams, you can create [cards](https://docs.microsoft.com/en-us/microsoftteams/platform/concepts/cards/cards-reference). 

Currently supported cards :

* Action Card, a card to usually display buttons
```kotlin
class TeamsCardAction(
    val actionTitle: String,
    val buttons: List<CardAction>)

//use extension bus.teamsMessageWithButtonCard(...)

```
* Hero Card, a card that typically contains a single large image, one or more buttons and text. 
```kotlin
class TeamsHeroCard(
    val title: String,
    val subtitle: String?,
    val attachmentContent: String,
    val images: List<CardImage>?,
    val buttons: List<CardAction>?,
    val tap: CardAction?
)
//use extension bus.teamsHeroCard(...)
```
* Carousel, to display a carousel of cards
```kotlin
class TeamsCarousel(val listMessage: List<TeamsBotMessage>)
//use extension bus.teamsCarousel(...)
```

Look at the [API documentation](https://javadoc.io/doc/ai.tock/tock-bot-connector-teams/latest/ai/tock/bot/connector/teams/messages/package-summary.html)
for more information.

## Deploy your bot on localhost (Tock Integrated Bot version)

[Ngrok](https://ngrok.com/) is your friend. Prefer the Basic offer, to have a custom subdomain in order to avoid to have to change the endpoint every time you reboot ngrok.

## Create an Azure Bot
Create an [Azure Bot resource](https://learn.microsoft.com/azure/bot-service/abs-quickstart) in the Azure portal,
then get its App ID (_Microsoft App ID_ in the bot configuration) and create a client secret
for this app in Microsoft Entra ID (_Manage Password_): they are the `appId` and the `password` of the connector.
For a _Single Tenant_ bot, also note the _App Tenant ID_: it is the `tenantId` of the connector.

## Configure the connector Teams in Tock Studio
You'll need your local endpoint, your appId and your password.

If the bot is registered as a _Single Tenant_ app in Azure, also set the optional `tenantId` field
to the ID (GUID) or domain name of its Microsoft Entra ID tenant: the access token is then requested from this tenant
instead of `botframework.com`. Leave it empty for a _Multi Tenant_ bot.

Prefer the tenant GUID to its domain name: the tokens of the Bot Framework Emulator identify the tenant by its GUID,
so a bot configured with a domain name cannot be tested with the Emulator.

![](statics/connector_teams.png)

## Talk to your bot on teams
[https://docs.microsoft.com/fr-fr/microsoftteams/add-bots#upload-your-bot-for-personal-chat](https://docs.microsoft.com/fr-fr/microsoftteams/add-bots#upload-your-bot-for-personal-chat)