import sbt.*

object Dependencies {
  private val circeVersion = "0.14.17"
  private val sttpClient3Version = "3.11.0"
  private val awsUtilsVersion = "0.1.341"
  private val elasticMqVersion = "1.7.1"
  private val nettyVersion = "4.1.142.Final"

  lazy val nettyOverrides: Seq[ModuleID] = Seq(
    "netty-buffer",
    "netty-codec",
    "netty-codec-http",
    "netty-codec-http2",
    "netty-codec-socks",
    "netty-common",
    "netty-handler",
    "netty-handler-proxy",
    "netty-resolver",
    "netty-transport",
    "netty-transport-classes-epoll",
    "netty-transport-native-unix-common"
  ).map("io.netty" % _ % nettyVersion)

  private val asyncHttpClientVersion = "2.16.1"
  lazy val asyncHttpClientOverrides: Seq[ModuleID] = Seq(
    "async-http-client",
    "async-http-client-netty-utils"
  ).map("org.asynchttpclient" % _ % asyncHttpClientVersion)

  lazy val sttp = "com.softwaremill.sttp.client3" %% "async-http-client-backend-cats" % sttpClient3Version
  lazy val sttpCirce = "com.softwaremill.sttp.client3" %% "circe" % sttpClient3Version
  lazy val circeCore = "io.circe" %% "circe-core" % circeVersion
  lazy val circeGeneric = "io.circe" %% "circe-generic" % circeVersion
  lazy val circeParser = "io.circe" %% "circe-parser" % circeVersion
  lazy val typesafe = "com.typesafe" % "config" % "1.4.10"
  lazy val scalaTags = "com.lihaoyi" %% "scalatags" % "0.13.1"
  lazy val kmsUtils =  "uk.gov.nationalarchives" %% "kms-utils" % awsUtilsVersion
  lazy val sesUtils =  "uk.gov.nationalarchives" %% "ses-utils" % awsUtilsVersion
  lazy val snsUtils =  "uk.gov.nationalarchives" %% "sns-utils" % awsUtilsVersion
  lazy val ecrUtils =  "uk.gov.nationalarchives" %% "ecr-utils" % awsUtilsVersion
  lazy val ssmUtils =  "uk.gov.nationalarchives" %% "ssm-utils" % awsUtilsVersion
  lazy val scalaTest = "org.scalatest" %% "scalatest" % "3.2.20"
  lazy val wiremock = "com.github.tomakehurst" % "wiremock" % "3.0.1"
  lazy val typesafeConfig = "com.typesafe" % "config" % "1.4.10"
  lazy val typeSafeLogging = "com.typesafe.scala-logging" %% "scala-logging" % "4.0.0"
  lazy val elasticMq = "org.elasticmq" %% "elasticmq-server" % elasticMqVersion
  lazy val transformSchemas = "uk.gov.nationalarchives" % "da-transform-schemas" % "2.15"
  lazy val notifyJavaClient = "uk.gov.service.notify" % "notifications-java-client" % "6.2.1-RELEASE"
}
