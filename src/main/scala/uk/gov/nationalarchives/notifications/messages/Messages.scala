package uk.gov.nationalarchives.notifications.messages

import cats.effect.IO
import cats.implicits._
import com.typesafe.config.{Config, ConfigFactory}
import io.circe.generic.auto._
import io.circe.syntax._
import sttp.client3._
import sttp.client3.asynchttpclient.cats.AsyncHttpClientCatsBackend
import sttp.model.MediaType
import uk.gov.nationalarchives.aws.utils.kms.KMSClients.kms
import uk.gov.nationalarchives.aws.utils.kms._
import uk.gov.nationalarchives.aws.utils.ses._
import uk.gov.nationalarchives.aws.utils.sns._
import uk.gov.nationalarchives.aws.utils.ssm.SSMClients.ssm
import uk.gov.nationalarchives.aws.utils.ssm.SSMUtils
import uk.gov.nationalarchives.notifications.decoders.DraftMetadataStepFunctionErrorDecoder.DraftMetadataStepFunctionError
import uk.gov.nationalarchives.notifications.decoders.ExportStatusDecoder.ExportStatusEvent
import uk.gov.nationalarchives.notifications.decoders.FileCheckFailureDecoder.FileCheckFailureEvent
import uk.gov.nationalarchives.notifications.decoders.BackendCheckFailureDecoder.BackendCheckFailureEvent
import uk.gov.nationalarchives.notifications.decoders.IncomingEvent
import uk.gov.nationalarchives.notifications.decoders.KeycloakEventDecoder.KeycloakEvent
import uk.gov.nationalarchives.notifications.decoders.MetadataDownloadDecoder.MetadataDownloadEvent
import uk.gov.nationalarchives.notifications.decoders.MetadataReviewRequestDecoder.MetadataReviewRequestEvent
import uk.gov.nationalarchives.notifications.decoders.MetadataReviewSubmittedDecoder.MetadataReviewSubmittedEvent
import uk.gov.nationalarchives.notifications.decoders.UploadEventDecoder.UploadEvent
import uk.gov.nationalarchives.notifications.decoders.UploadFailedDecoder.UploadFailedEvent
import uk.gov.nationalarchives.notifications.decoders.UsersDisabledEventDecoder.UsersDisabledEvent
import uk.gov.nationalarchives.notifications.messages.EventMessages.{GovUKEmailDetails, SlackMessage, SnsMessageDetails}
import uk.gov.service.notify.NotificationClient

import scala.jdk.CollectionConverters._
import scala.util.Try

trait Messages[T <: IncomingEvent, TContext] {
  def context(incomingEvent: T): IO[TContext]

  def email(incomingEvent: T, context: TContext): Option[SESUtils.Email] = None

  def slack(incomingEvent: T, context: TContext): Option[SlackMessage] = None

  def sns(incomingEvent: T, context: TContext): Option[SnsMessageDetails] = None

  def govUkNotifyEmail(incomingEvent: T, context: TContext): List[GovUKEmailDetails] = Nil
}

object Messages {
  private val env = sys.env.getOrElse("ENVIRONMENT", "test")
  val config: Config = ConfigFactory.load(s"application.$env.conf").withFallback(ConfigFactory.load())
  val kmsUtils: KMSUtils = KMSUtils(kms(config.getString("kms.endpoint")), Map("LambdaFunctionName" -> config.getString("function.name")))
  private val ssmUtils = SSMUtils(ssm(config.getString("ssm.endpoint")))
  private val slackWebhooks = List(
    "slack.webhook.url",
    "slack.webhook.judgment_url",
    "slack.webhook.standard_url",
    "slack.webhook.tdr_url",
    "slack.webhook.export_url",
    "slack.webhook.bau_url",
    "slack.webhook.tdr_transfers_url",
    "slack.webhook.tdr_releases_url",
    "slack.webhook.tdr_dev_notifications_url",
    "slack.webhook.tdr_admin_action_alert_url"
  )
  val eventConfig: Map[String, String] = List(
    "alerts.ecr-scan.mute",
    "ses.email.to",
    "sns.topic.da_event_bus_arn",
    "gov_uk_notify.external_emails_on",
    "gov_uk_notify.api_key",
    "gov_uk_notify.transfer_complete_dta_template_id",
    "gov_uk_notify.transfer_complete_tb_template_id",
    "gov_uk_notify.metadata_review_requested_dta_template_id",
    "gov_uk_notify.metadata_review_requested_tb_template_id",
    "gov_uk_notify.metadata_review_rejected_template_id",
    "gov_uk_notify.metadata_review_approved_template_id",
    "gov_uk_notify.upload_failed_template_id",
    "gov_uk_notify.upload_complete_template_id",
    "gov_uk_notify.file_check_failure_template_id",
    "tdr_inbox_email_address"
  ).flatMap { configName =>
    Try(config.getString(configName)).toOption
      .map(configValue => configName -> kmsUtils.decryptValue(configValue))
  }.toMap ++ slackWebhooks.map(configName => configName -> ssmUtils.getParameterValue(config.getString(configName))).toMap

  def sendMessages[T <: IncomingEvent, TContext](incomingEvent: T, environment: String = env)(implicit messages: Messages[T, TContext]): IO[String] = {
    val sendEmails = environment != "dev"
    for {
      context <- messages.context(incomingEvent)
      operations = List(
        if (sendEmails) sendEmailMessage(incomingEvent, context) else IO.pure(None),
        if (sendEmails) sendGovUkNotifyEmailMessages(incomingEvent, context) else IO.pure(None),
        sendSlackMessage(incomingEvent, context),
        sendSNSMessage(incomingEvent, context)
      )
      result <- runIndependently(operations)
    } yield result
  }

  private def runIndependently(operations: List[IO[Option[String]]]): IO[String] =
    operations.traverse(_.attempt).flatMap { results =>
      results.collectFirst { case Left(error) => error } match {
        case Some(error) => IO.raiseError[String](error)
        case None =>
          val messages = results.collect { case Right(Some(message)) => message }
          if (messages.isEmpty) IO.pure("No messages have been sent")
          else IO.pure(messages.foldLeft("")(_ |+| _))
      }
    }

  private def sendEmailMessage[T <: IncomingEvent, TContext](incomingEvent: T, context: TContext)(implicit messages: Messages[T, TContext]): IO[Option[String]] =
    IO.defer {
      messages.email(incomingEvent, context) match {
        case None => IO.pure(None)
        case Some(email) =>
          IO.fromTry(SESUtils(SESClients.ses(config.getString("ses.endpoint"))).sendEmail(email).map(_.messageId())).map(Some(_))
      }
    }

  private def sendGovUkNotifyEmailMessages[T <: IncomingEvent, TContext](incomingEvent: T, context: TContext)(implicit messages: Messages[T, TContext]): IO[Option[String]] =
    IO.defer {
      val notifyClient = new NotificationClient(
        eventConfig("gov_uk_notify.api_key"),
        config.getString("gov_uk_notify.endpoint")
      )
      val emailOperations = messages.govUkNotifyEmail(incomingEvent, context).map { emailDetails =>
        IO.defer {
          IO.fromTry(Try {
            notifyClient.sendEmail(
              emailDetails.templateId,
              emailDetails.userEmail,
              emailDetails.personalisation.asJava,
              emailDetails.reference
            )
          }.map(_.getNotificationId.toString)).map(Some(_))
        }
      }
      if (emailOperations.isEmpty) IO.pure(None)
      else runIndependently(emailOperations).map(Some(_))
    }

  private def sendSNSMessage[T <: IncomingEvent, TContext](incomingEvent: T, context: TContext)(implicit messages: Messages[T, TContext]): IO[Option[String]] =
    IO.defer {
      messages.sns(incomingEvent, context) match {
        case None => IO.pure(None)
        case Some(snsMessageDetails) =>
          val endpoint = config.getString("sns.endpoint")
          val messageBody = snsMessageDetails.messageBody
          val topicArn = snsMessageDetails.snsTopic
          IO(SNSUtils(SNSClients.sns(endpoint)).publish(messageBody, topicArn).toString).map(Some(_))
      }
    }

  private def sendSlackMessage[T <: IncomingEvent, TContext](incomingEvent: T, context: TContext)(implicit messages: Messages[T, TContext]): IO[Option[String]] =
    IO.defer {
      val urls = webhookUrlsForEvent(incomingEvent)
      messages.slack(incomingEvent, context) match {
        case None => IO.pure(None)
        case Some(message) =>
          AsyncHttpClientCatsBackend.resource[IO]().use { backend =>
            runWebhookRequests(urls.toList.map { url =>
              backend.send(buildRequest(message, url)).flatMap { response =>
                IO.fromEither(response.body.left.map(e => new RuntimeException(e)))
              }
            }).map(Some(_))
          }
      }
    }

  private def runWebhookRequests(requests: List[IO[String]]): IO[String] =
    requests.traverse(_.attempt).flatMap { results =>
      results.collectFirst { case Left(error) => error } match {
        case Some(error) => IO.raiseError[String](error)
        case None => IO.pure(results.collect { case Right(message) => message }.mkString("\n"))
      }
    }

  private def buildRequest(message: SlackMessage, webhookUrl: String) =
    basicRequest.post(uri"$webhookUrl").body(message.asJson.noSpaces).contentType(MediaType.ApplicationJson)

  private def webhookUrlsForEvent[TContext, T <: IncomingEvent](incomingEvent: T): Seq[String] = {

    val eventConfigForMetadataReview: String => Seq[String] = (environment: String) => if (environment == "prod") {
      Seq(eventConfig("slack.webhook.tdr_transfers_url"))
    } else {
      Seq(eventConfig("slack.webhook.tdr_releases_url"))
    }

    incomingEvent match {
      case ev: ExportStatusEvent if ev.environment == "prod" && ev.successDetails.exists(_.consignmentType == "judgment") =>
        Seq(eventConfig("slack.webhook.judgment_url"))
      case ev: ExportStatusEvent if ev.environment == "prod" &&
        ev.successDetails.exists(details => details.consignmentType == "standard" || details.consignmentType == "historicalTribunal") =>
        Seq(Seq(eventConfig("slack.webhook.standard_url")), eventConfigForMetadataReview(ev.environment)).flatten
      case ev: ExportStatusEvent =>
        val failureEscalationUrl = Option.when(ev.environment == "prod" && !ev.success)(eventConfig("slack.webhook.tdr_url"))
        Seq(Some(eventConfig("slack.webhook.export_url")), failureEscalationUrl).flatten
      case ev: KeycloakEvent if ev.tdrEnv == "prod" => Seq(eventConfig("slack.webhook.tdr_url"))
      case ev: KeycloakEvent if ev.tdrEnv != "prod" => Seq(eventConfig("slack.webhook.bau_url"))
      case _: DraftMetadataStepFunctionError => Seq(eventConfig("slack.webhook.tdr_url"))
      case _: MetadataDownloadEvent => Seq(eventConfig("slack.webhook.tdr_admin_action_alert_url"))
      case ev: MetadataReviewRequestEvent => eventConfigForMetadataReview(ev.environment)
      case ev: MetadataReviewSubmittedEvent => eventConfigForMetadataReview(ev.environment)
      case ev: UsersDisabledEvent => if (ev.environment == "prod") Seq(eventConfig("slack.webhook.tdr_url")) else Seq(eventConfig("slack.webhook.url"))
      case ev: UploadEvent => if (ev.environment == "prod") Seq(eventConfig("slack.webhook.tdr_url")) else Seq(eventConfig("slack.webhook.tdr_dev_notifications_url"))
      case ev: FileCheckFailureEvent => if (ev.environment == "prod") Seq(eventConfig("slack.webhook.tdr_transfers_url")) else Seq(eventConfig("slack.webhook.tdr_releases_url"))
      case ev: BackendCheckFailureEvent => if (ev.environment == "prod") Seq(eventConfig("slack.webhook.tdr_transfers_url")) else Seq(eventConfig("slack.webhook.tdr_releases_url"))
      case ev: UploadFailedEvent => if (ev.environment == "prod") Seq(eventConfig("slack.webhook.tdr_transfers_url")) else Seq(eventConfig("slack.webhook.tdr_releases_url"))
      case _ => Seq(eventConfig("slack.webhook.url"))
    }
  }
}
