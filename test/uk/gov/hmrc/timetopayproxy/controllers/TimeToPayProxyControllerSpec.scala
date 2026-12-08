/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.timetopayproxy.controllers

import cats.data.{ EitherT, NonEmptyList }
import cats.syntax.either.*
import org.scalamock.scalatest.MockFactory
import org.scalatest.matchers.should.Matchers.*
import org.scalatest.wordspec.AnyWordSpec
import play.api.http.{ MimeTypes, Status }
import play.api.libs.json.{ JsArray, JsObject, JsValue, Json }
import play.api.mvc.{ ControllerComponents, Result }
import play.api.test.Helpers.*
import play.api.test.{ FakeRequest, Helpers }
import uk.gov.hmrc.auth.core.PlayAuthConnector
import uk.gov.hmrc.auth.core.authorise.Predicate
import uk.gov.hmrc.auth.core.retrieve.{ EmptyRetrieval, Retrieval }
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.timetopayproxy.actions.auth.ReadAuthoriseAction
import uk.gov.hmrc.timetopayproxy.actions.auth.StoredEnrolmentScope.ReadTimeToPayProxy
import uk.gov.hmrc.timetopayproxy.actions.correlationid.CorrelationIdPopulationAction
import uk.gov.hmrc.timetopayproxy.config.FeatureSwitch
import uk.gov.hmrc.timetopayproxy.models.*
import uk.gov.hmrc.timetopayproxy.models.affordablequotes.*
import uk.gov.hmrc.timetopayproxy.models.cdcs.chargemigration.{ ChargeMigration, ChargeMigrationRequest, ChargeMigrationResponse, ReplacementCharge }
import uk.gov.hmrc.timetopayproxy.models.currency.GbpPounds
import uk.gov.hmrc.timetopayproxy.models.error.TtppEnvelope.TtppEnvelope
import uk.gov.hmrc.timetopayproxy.models.error.{ ConnectorError, ProxyEnvelopeError, TtppEnvelope, TtppErrorResponse }
import uk.gov.hmrc.timetopayproxy.models.featureSwitches.{ ChargeMigrationEnabled, EnrolmentAuthEnabled, SaRelease2Enabled }
import uk.gov.hmrc.timetopayproxy.models.saonly.chargeInfoApi.*
import uk.gov.hmrc.timetopayproxy.models.saonly.common.*
import uk.gov.hmrc.timetopayproxy.models.saonly.common.apistatus.{ ApiName, ApiStatus, ApiStatusCode }
import uk.gov.hmrc.timetopayproxy.models.saonly.ttpcancel.*
import uk.gov.hmrc.timetopayproxy.models.saonly.ttpfullamend.*
import uk.gov.hmrc.timetopayproxy.models.saonly.ttpinform.{ TtpInformRequest, TtpInformSuccessfulResponse }
import uk.gov.hmrc.timetopayproxy.services.{ ChargeMigrationService, TTPEService, TTPQuoteService, TtpFeedbackLoopService }

import java.time.{ Instant, LocalDate, LocalDateTime }
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{ ExecutionContext, Future }

class TimeToPayProxyControllerSpec extends AnyWordSpec with MockFactory {

  private val authConnector: PlayAuthConnector = mock[PlayAuthConnector]
  private val cc: ControllerComponents = Helpers.stubControllerComponents()
  private val featureSwitch: FeatureSwitch = mock[FeatureSwitch]

  private val correlationIdPopulationAction: CorrelationIdPopulationAction = new CorrelationIdPopulationAction()
  private val readAuthoriseAction: ReadAuthoriseAction =
    new ReadAuthoriseAction(authConnector, cc, featureSwitch)

  private val ttpQuoteService = mock[TTPQuoteService]
  private val ttpeService = mock[TTPEService]
  private val ttpFeedbackLoopService = mock[TtpFeedbackLoopService]
  private val chargeMigrationService = mock[ChargeMigrationService]
  private val controller =
    new TimeToPayProxyController(
      correlationIdPopulationAction,
      readAuthoriseAction,
      cc,
      ttpQuoteService,
      ttpFeedbackLoopService,
      chargeMigrationService,
      ttpeService,
      featureSwitch
    )

  private val generateQuoteRequest = GenerateQuoteRequest(
    CustomerReference("customerReference"),
    ChannelIdentifier.Advisor,
    PlanToGenerateQuote(
      QuoteType.Duration,
      LocalDate.of(2021, 1, 1),
      LocalDate.of(2021, 1, 1),
      Some(1),
      Some(FrequencyLowercase.Annually),
      Some(Duration(12)),
      Some(1),
      Some(LocalDate.now()),
      PaymentPlanType.TimeToPay
    ),
    List(),
    List(),
    regimeType = None
  )

  val queryParameterNotMatchingPayload =
    "customerReference and planId in the query parameters should match the ones in the request payload"

  private val createPlanRequest =
    CreatePlanRequest(
      CustomerReference("customerReference"),
      QuoteReference("quoteReference"),
      ChannelIdentifier.Advisor,
      PlanToCreatePlan(
        QuoteId("quoteId"),
        QuoteType.Duration,
        LocalDate.now(),
        LocalDate.now(),
        Some(100),
        PaymentPlanType.TimeToPay,
        false,
        2,
        Some(FrequencyLowercase.Single),
        Some(Duration(2)),
        Some(PaymentMethod.Bacs),
        Some(PaymentReference("ref123")),
        Some(LocalDate.now()),
        Some(100),
        100,
        10,
        10,
        10
      ),
      List(
        CreatePlanDebtItemCharge(
          DebtItemChargeId("debtItemChargeId"),
          "1525",
          "1000",
          100,
          Some(LocalDate.now()),
          List(Payment(LocalDate.parse("2020-01-01"), 100)),
          None,
          None,
          None,
          None
        )
      ),
      List(PaymentInformation(PaymentMethod.Bacs, Some(PaymentReference("ref123")))),
      List(CustomerPostCode(PostCode("NW1 AB1"), LocalDate.now())),
      List(
        Instalment(
          DebtItemChargeId("id1"),
          LocalDate.now(),
          100,
          100,
          0.24,
          1,
          10,
          90
        )
      ),
      None
    )

  val viewPlanResponse: ViewPlanResponse = ViewPlanResponse(
    CustomerReference(value = "customerRef1234"),
    ChannelIdentifier.Advisor,
    ViewPlanResponsePlan(
      PlanId("planId123"),
      CaseId("caseId123"),
      QuoteId("quoteId"),
      LocalDate.now(),
      QuoteType.InstalmentAmount,
      PaymentPlanType.TimeToPay,
      thirdPartyBank = true,
      0,
      None,
      None,
      0,
      0.0,
      0,
      0.0
    ),
    Seq(
      DebtItemCharge(
        DebtItemChargeId("debtItemChargeId1"),
        "1546",
        "1090",
        100,
        Some(LocalDate.parse("2021-05-13")),
        List(Payment(LocalDate.parse("2021-05-13"), 100))
      )
    ),
    Seq.empty[PaymentInformation],
    Seq.empty[CustomerPostCode],
    Seq(
      Instalment(
        DebtItemChargeId("debtItemChargeId"),
        LocalDate.parse("2021-05-01"),
        100,
        100,
        0.26,
        1,
        10.20,
        100
      ),
      Instalment(
        debtItemChargeId = DebtItemChargeId("debtItemChargeId"),
        dueDate = LocalDate.parse("2021-06-01"),
        amountDue = 100,
        expectedPayment = 100,
        interestRate = 0.26,
        instalmentNumber = 2,
        instalmentInterestAccrued = 10.20,
        instalmentBalance = 100
      )
    ),
    collections = Collections(
      None,
      List(
        RegularCollection(dueDate = LocalDate.parse("2021-05-01"), amountDue = 100),
        RegularCollection(dueDate = LocalDate.parse("2021-06-01"), amountDue = 100)
      )
    )
  )

  "POST /individuals/time-to-pay-proxy/quote" should {
    "return 200" when {
      "service returns success" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val responseFromTtp = GenerateQuoteResponse(
          QuoteReference("quoteReference"),
          CustomerReference("customerReference"),
          QuoteType.Duration,
          LocalDate.now(),
          1,
          100,
          0.6,
          0.9,
          0.9,
          List(
            Instalment(
              debtItemChargeId = DebtItemChargeId("dutyId"),
              dueDate = LocalDate.parse("2022-01-01"),
              amountDue = 100,
              expectedPayment = 100,
              interestRate = 0.1,
              instalmentNumber = 1,
              instalmentInterestAccrued = 0.5,
              instalmentBalance = 10
            )
          ),
          Collections(
            Some(InitialCollection(LocalDate.now(), 1)),
            List(RegularCollection(LocalDate.parse("2022-01-01"), 100))
          )
        )

        (ttpQuoteService
          .generateQuote(_: GenerateQuoteRequest, _: Map[String, Seq[String]])(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(generateQuoteRequest, *, *, *)
          .returning(TtppEnvelope(responseFromTtp))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/quote")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[GenerateQuoteRequest](generateQuoteRequest))
        val response: Future[Result] = controller.generateQuote()(fakeRequest)
        status(response) shouldBe Status.OK
        contentAsJson(response) shouldBe Json.toJson[GenerateQuoteResponse](
          responseFromTtp
        )
      }
    }
    val wrongFormattedBody = """{
                                  "customerReference": "uniqRef1234",
                                  "quoteReference": "quoteRef1234",
                                  "channelIdentifier": "advisor",
                                  "plan": {
                                    "quoteType": "instalmentAmount",
                                    "quoteDate": "2021-09-08",
                                    "instalmentStartDate": "2021-05-13",
                                    "instalmentAmount": true,
                                    "initialPaymentDate": "2021-05-13",
                                    "paymentPlanType": "timeToPay",
                                    "thirdPartyBank": true,
                                    "numberOfInstalments": 1,
                                    "frequency": "annually",
                                    "duration": 12,
                                    "initialPaymentAmount": 100,
                                    "totalDebtincInt": 10,
                                    "totalInterest": 0.14,
                                    "interestAccrued": 10,
                                    "planInterest": 0.24
                                  },
                                  "debtItemCharges": [],
                                  "customerPostCodes": []
                                }"""
    "return 400" when {
      "request body is in wrong format" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/quote")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.parse(wrongFormattedBody))

        val response: Future[Result] = controller.generateQuote()(fakeRequest)

        status(response) shouldBe Status.BAD_REQUEST
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "Invalid GenerateQuoteRequest payload: Payload has a missing field or an invalid format. Field name: instalmentAmount. "
      }
    }

    "return 500" when {
      "service returns failure" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpConnector =
          ConnectorError(500, "Internal Service Error")
        (ttpQuoteService
          .generateQuote(_: GenerateQuoteRequest, _: Map[String, Seq[String]])(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(generateQuoteRequest, *, *, *)
          .returning(
            TtppEnvelope(errorFromTtpConnector.asLeft[GenerateQuoteResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/quote")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[GenerateQuoteRequest](generateQuoteRequest))
        val response: Future[Result] = controller.generateQuote()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "Internal Service Error"

      }
    }
  }

  "GET /individuals/time-to-pay-proxy/quote/:customerReference/:planId" should {
    "return a 200 given a successful response" in {

      (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(*, *, *, *)
        .returning(Future.successful(()))

      (ttpQuoteService
        .getExistingPlan(_: CustomerReference, _: PlanId)(
          _: ExecutionContext,
          _: HeaderCarrier
        ))
        .expects(*, *, *, *)
        .returning(TtppEnvelope(viewPlanResponse))

      val fakeRequest = FakeRequest(
        "GET",
        "/individuals/time-to-pay-proxy/quote/customerReference/planId"
      )
      val response: Future[Result] =
        controller.viewPlan("customerReference", "planId")(fakeRequest)

      status(response) shouldBe Status.OK
    }

    "return a 404 if the quote is not found" in {

      (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(*, *, *, *)
        .returning(Future.successful(()))

      val errorFromTtpConnector = ConnectorError(404, "Not Found")
      (ttpQuoteService
        .getExistingPlan(_: CustomerReference, _: PlanId)(
          _: ExecutionContext,
          _: HeaderCarrier
        ))
        .expects(*, *, *, *)
        .returning(TtppEnvelope(errorFromTtpConnector.asLeft[ViewPlanResponse]))

      val fakeRequest = FakeRequest(
        "GET",
        "/individuals/time-to-pay-proxy/quote/customerReference/planId"
      )
      val response: Future[Result] =
        controller.viewPlan("customerReference", "planId")(fakeRequest)

      status(response) shouldBe Status.NOT_FOUND
    }

    "return 500 if the underlying service fails" in {

      (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(*, *, *, *)
        .returning(Future.successful(()))

      val errorFromTtpConnector = ConnectorError(500, "Internal Service Error")
      (ttpQuoteService
        .getExistingPlan(_: CustomerReference, _: PlanId)(
          _: ExecutionContext,
          _: HeaderCarrier
        ))
        .expects(*, *, *, *)
        .returning(TtppEnvelope(errorFromTtpConnector.asLeft[ViewPlanResponse]))

      val fakeRequest = FakeRequest(
        "GET",
        "/individuals/time-to-pay-proxy/quote/customerReference/planId"
      )
      val response: Future[Result] =
        controller.viewPlan("customerReference", "planId")(fakeRequest)

      status(response) shouldBe Status.INTERNAL_SERVER_ERROR
    }
  }

  "PUT /individuals/time-to-pay-proxy/quote/:customerReference/:planId" should {
    val updatePlanRequest =
      UpdatePlanRequest(
        CustomerReference("customerReference"),
        PlanId("planId"),
        UpdateType("updateType"),
        None,
        Some(PlanStatus.Success),
        None,
        Some(CancellationReason("reason")),
        Some(true),
        Some(
          List(
            PaymentInformation(PaymentMethod.Bacs, Some(PaymentReference("reference")))
          )
        )
      )

    def testControllerForPUT(
      updatePlanRequestJson: JsValue,
      expectedStatus: Int,
      expectedResponseJson: JsValue,
      customerReferenceQueryParameter: String,
      planIdQueryParameter: String,
      ttpServiceResponse: Option[TtppEnvelope[UpdatePlanResponse]]
    )(implicit position: org.scalactic.source.Position): Unit = {
      (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(*, *, *, *)
        .returning(Future.successful(()))

      ttpServiceResponse.foreach {
        (ttpQuoteService
          .updatePlan(_: UpdatePlanRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(updatePlanRequestJson.as[UpdatePlanRequest], *, *)
          .returning(_)
      }

      val fakeRequest: FakeRequest[JsValue] = FakeRequest(
        "PUT",
        s"/individuals/time-to-pay-proxy/quote/$customerReferenceQueryParameter/$planIdQueryParameter"
      ).withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
        .withBody(updatePlanRequestJson)

      val response: Future[Result] = controller.updatePlan(
        customerReferenceQueryParameter,
        planIdQueryParameter
      )(fakeRequest)

      status(response) shouldBe expectedStatus

      contentAsJson(response) shouldBe expectedResponseJson
    }

    def runUpdatePlanTest(paymentMethod: PaymentMethod): Unit = {
      val request = updatePlanRequest.copy(
        payments = Some(
          List(
            PaymentInformation(paymentMethod, Some(PaymentReference("reference")))
          )
        )
      )

      val updatePlanResponse = UpdatePlanResponse(
        CustomerReference("customerReference"),
        PlanId("pageId"),
        PlanStatus.Success,
        LocalDate.now()
      )

      testControllerForPUT(
        Json.toJson(request),
        Status.OK,
        Json.toJson(updatePlanResponse),
        updatePlanRequest.customerReference.value,
        updatePlanRequest.planId.value,
        Some(TtppEnvelope(updatePlanResponse))
      )
    }

    "return 200" when {
      "service returns success" in {
        val updatePlanResponse: UpdatePlanResponse = UpdatePlanResponse(
          CustomerReference("customerReference"),
          PlanId("pageId"),
          PlanStatus.Success,
          LocalDate.now
        )

        val ttpServiceResponse: TtppEnvelope[UpdatePlanResponse] = TtppEnvelope(updatePlanResponse)

        testControllerForPUT(
          Json.toJson(updatePlanRequest),
          Status.OK,
          Json.toJson(updatePlanResponse),
          updatePlanRequest.customerReference.value,
          updatePlanRequest.planId.value,
          Some(ttpServiceResponse)
        )
      }

      "when payment method is one of the supported values" in
        List(
          PaymentMethod.Bacs,
          PaymentMethod.BankPayments,
          PaymentMethod.CardPayment,
          PaymentMethod.Cheque,
          PaymentMethod.DirectDebit,
          PaymentMethod.OnGoingAward
        ).foreach(runUpdatePlanTest)

      "when paymentMethod is not directDebit and paymentReference is missing" in {
        val updatePlanRequestMissingPaymentReference: UpdatePlanRequest =
          Json
            .obj(
              "customerReference" -> "customerRef1234",
              "planId"            -> "planId1234",
              "planStatus"        -> "success",
              "updateType"        -> "paymentDetails",
              "thirdPartyBank"    -> false,
              "payments"          ->
                JsArray(
                  List(
                    Json.obj(
                      "paymentMethod" -> "cardPayment"
                    )
                  )
                )
            )
            .as[UpdatePlanRequest]

        val updatePlanResponse: UpdatePlanResponse = UpdatePlanResponse(
          CustomerReference("customerRef1234"),
          PlanId("planId1234"),
          PlanStatus.Success,
          LocalDate.now
        )

        testControllerForPUT(
          Json.toJson(updatePlanRequestMissingPaymentReference),
          Status.OK,
          Json.toJson(updatePlanResponse),
          updatePlanRequestMissingPaymentReference.customerReference.value,
          updatePlanRequestMissingPaymentReference.planId.value,
          Some(TtppEnvelope(updatePlanResponse))
        )
      }

      "when planStatus is missing for a non 'planStatus' updateType" in {

        val updatePlanRequestMissingPlanStatus: UpdatePlanRequest =
          Json
            .obj(
              "customerReference" -> "customerRef1234",
              "planId"            -> "planId1234",
              "updateType"        -> "paymentDetails",
              "thirdPartyBank"    -> false,
              "payments"          ->
                JsArray(
                  List(
                    Json.obj(
                      "paymentMethod" -> "cardPayment"
                    )
                  )
                )
            )
            .as[UpdatePlanRequest]

        val updatePlanResponse: UpdatePlanResponse = UpdatePlanResponse(
          CustomerReference("customerRef1234"),
          PlanId("planId1234"),
          PlanStatus.Success,
          LocalDate.now
        )

        testControllerForPUT(
          Json.toJson(updatePlanRequestMissingPlanStatus),
          Status.OK,
          Json.toJson(updatePlanResponse),
          updatePlanRequestMissingPlanStatus.customerReference.value,
          updatePlanRequestMissingPlanStatus.planId.value,
          Some(TtppEnvelope(updatePlanResponse))
        )
      }

      "channelIdentifier is valid" in {
        val updatePlanRequestValidChannelIdentifier: UpdatePlanRequest =
          Json
            .obj(
              "customerReference" -> "customerReference",
              "planId"            -> "planId",
              "updateType"        -> "updateType",
              "channelIdentifier" -> "advisor"
            )
            .as[UpdatePlanRequest]

        val updatePlanResponse: UpdatePlanResponse = UpdatePlanResponse(
          CustomerReference("customerReference"),
          PlanId("planId"),
          PlanStatus.Success,
          LocalDate.now
        )

        testControllerForPUT(
          Json.toJson(updatePlanRequestValidChannelIdentifier),
          Status.OK,
          Json.toJson(updatePlanResponse),
          updatePlanRequestValidChannelIdentifier.customerReference.value,
          updatePlanRequestValidChannelIdentifier.planId.value,
          Some(TtppEnvelope(updatePlanResponse))
        )
      }
    }

    "return 500" when {
      "service returns failure" in {

        val errorStatus: Int = Status.INTERNAL_SERVER_ERROR

        val connectorError: ConnectorError = ConnectorError(errorStatus, "Internal Service Error")

        testControllerForPUT(
          Json.toJson(updatePlanRequest),
          errorStatus,
          Json.toJson(TtppErrorResponse(connectorError.statusCode, connectorError.message)),
          updatePlanRequest.customerReference.value,
          updatePlanRequest.planId.value,
          Some(TtppEnvelope(connectorError.asLeft[UpdatePlanResponse]))
        )
      }
    }

    "return 400" when {
      "customerReference on query parameters do not match customer reference in payload" in {

        val wrongCustomerReferenceQueryParameter: String = s"${updatePlanRequest.customerReference.value}-wrong"

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          Json.toJson(updatePlanRequest),
          errorStatus,
          Json.toJson(TtppErrorResponse(errorStatus, queryParameterNotMatchingPayload)),
          wrongCustomerReferenceQueryParameter,
          updatePlanRequest.planId.value,
          ttpServiceResponse = None
        )

      }
      "planId on query parameters do not match planId in payload" in {

        val wrongPlanIdInQueryParameter: String = s"${updatePlanRequest.planId.value}-wrong"

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          Json.toJson(updatePlanRequest),
          errorStatus,
          Json.toJson(TtppErrorResponse(errorStatus, queryParameterNotMatchingPayload)),
          updatePlanRequest.customerReference.value,
          wrongPlanIdInQueryParameter,
          ttpServiceResponse = None
        )
      }
      "missing paymentReference in payments and paymentMethod is directDebit" in {

        val updatePlanRequestDirectDebitMissingPaymentReferenceJson: JsValue =
          Json
            .obj(
              "customerReference" -> "customerRef1234",
              "planId"            -> "planId1234",
              "updateType"        -> "paymentDetails",
              "thirdPartyBank"    -> false,
              "payments"          ->
                JsArray(
                  List(
                    Json.obj(
                      "paymentMethod" -> "directDebit"
                    )
                  )
                )
            )

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          Json.toJson(updatePlanRequestDirectDebitMissingPaymentReferenceJson),
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Could not parse body due to requirement failed: Direct Debit should always have payment reference"
            )
          ),
          "customerRef1234",
          "planId1234",
          ttpServiceResponse = None
        )
      }

      "paymentReference is empty in payments when paymentMethod is directDebit" in {

        val updatePlanRequestDirectDebitEmptyPaymentReferenceJson: JsValue =
          Json.obj(
            "customerReference" -> "customerRef1234",
            "planId"            -> "planId1234",
            "updateType"        -> "paymentDetails",
            "thirdPartyBank"    -> false,
            "payments"          ->
              JsArray(
                List(
                  Json.obj(
                    "paymentMethod"    -> "directDebit",
                    "paymentReference" -> ""
                  )
                )
              )
          )

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          updatePlanRequestDirectDebitEmptyPaymentReferenceJson,
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Could not parse body due to requirement failed: Direct Debit should always have payment reference"
            )
          ),
          "customerRef1234",
          "planId1234",
          ttpServiceResponse = None
        )
      }

      "paymentReference in payments is empty" in {

        val updatePlanRequestCardPaymentEmptyPaymentReference: JsValue =
          Json.obj(
            "customerReference" -> "customerRef1234",
            "planId"            -> "planId1234",
            "updateType"        -> "paymentDetails",
            "thirdPartyBank"    -> false,
            "payments"          ->
              JsArray(
                List(
                  Json.obj(
                    "paymentMethod"    -> "cardPayment",
                    "paymentReference" -> ""
                  )
                )
              )
          )

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          updatePlanRequestCardPaymentEmptyPaymentReference,
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Could not parse body due to requirement failed: paymentReference should not be empty"
            )
          ),
          "customerRef1234",
          "planId1234",
          ttpServiceResponse = None
        )
      }

      "missing field planStatus when the updateType is planStatus" in {

        val updatePlanRequestPlanStatusMissing: JsValue =
          Json.obj(
            "customerReference" -> "custReference1234",
            "planId"            -> "planId1234",
            "updateType"        -> "planStatus",
            "thirdPartyBank"    -> false
          )

        val errorStatus = Status.BAD_REQUEST

        testControllerForPUT(
          updatePlanRequestPlanStatusMissing,
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Could not parse body due to requirement failed: Invalid UpdatePlanRequest payload: Payload has a missing field or an invalid format. Field name: planStatus."
            )
          ),
          "custReference1234",
          "planId1234",
          ttpServiceResponse = None
        )
      }

      "missing field paymentMethod when the updateType is paymentDetails" in {

        val updatePlanRequestPaymentMethodMissing: JsValue =
          Json.obj(
            "customerReference" -> "custReference1234",
            "planId"            -> "planId1234",
            "updateType"        -> "paymentDetails",
            "thirdPartyBank"    -> false,
            "payments"          ->
              JsArray(
                List(
                  Json.obj(
                    "paymentMethod"    -> "",
                    "paymentReference" -> "paymentRef123"
                  )
                )
              )
          )

        val errorStatus = Status.BAD_REQUEST

        testControllerForPUT(
          updatePlanRequestPaymentMethodMissing,
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Invalid UpdatePlanRequest payload: Payload has a missing field or an invalid format. Field name: paymentMethod. Valid enum value should be provided"
            )
          ),
          "custReference1234",
          "planId1234",
          ttpServiceResponse = None
        )
      }

      "channelIdentifier is invalid" in {

        val updatePlanRequestInvalidChannelIdentifierJson: JsValue =
          Json.obj(
            "customerReference" -> "customerReference",
            "planId"            -> "planId",
            "updateType"        -> "updateType",
            "channelIdentifier" -> "invalidChannelIdentifier"
          )

        val errorStatus: Int = Status.BAD_REQUEST

        testControllerForPUT(
          updatePlanRequestInvalidChannelIdentifierJson,
          errorStatus,
          Json.toJson(
            TtppErrorResponse(
              errorStatus,
              "Invalid UpdatePlanRequest payload: Payload has a missing field or an invalid format. Field name: channelIdentifier. Valid enum value should be provided"
            )
          ),
          "customerReference",
          "planId",
          ttpServiceResponse = None
        )
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/quote/arrangement" should {
    "return 200" when {
      "service returns success" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val createPlanResponse = CreatePlanResponse(
          CustomerReference("customerReference"),
          PlanId("planId"),
          CaseId("caseId"),
          PlanStatus.Success
        )
        (ttpQuoteService
          .createPlan(_: CreatePlanRequest, _: Map[String, Seq[String]])(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(createPlanRequest, *, *, *)
          .returning(TtppEnvelope(createPlanResponse))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/quote/arrangement")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[CreatePlanRequest](createPlanRequest))
        val response: Future[Result] = controller.createPlan()(fakeRequest)
        status(response) shouldBe Status.OK
        contentAsJson(response) shouldBe Json.toJson[CreatePlanResponse](
          createPlanResponse
        )
      }
    }
    "return 500" when {
      "service returns failure" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpConnector =
          ConnectorError(500, "Internal Service Error")
        (ttpQuoteService
          .createPlan(_: CreatePlanRequest, _: Map[String, Seq[String]])(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(createPlanRequest, *, *, *)
          .returning(
            TtppEnvelope(errorFromTtpConnector.asLeft[CreatePlanResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/quote/arrangement")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[CreatePlanRequest](createPlanRequest))
        val response: Future[Result] = controller.createPlan()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/self-serve/affordable-quotes" should {
    val affordableQuotesRequest = AffordableQuotesRequest(
      channelIdentifier = "eSSTTP",
      paymentPlanAffordableAmount = 500,
      paymentPlanFrequency = FrequencyCapitalised.Monthly,
      paymentPlanMaxLength = Duration(6),
      paymentPlanMinLength = Duration(1),
      accruedDebtInterest = 500,
      paymentPlanStartDate = LocalDate.parse("2022-02-02"),
      initialPaymentDate = Some(LocalDate.parse("2022-02-02")),
      initialPaymentAmount = Some(500),
      debtItemCharges = List(
        DebtItemChargeSelfServe(
          outstandingDebtAmount = 100000,
          mainTrans = "1525",
          subTrans = "1000",
          DebtItemChargeId("ChargeRef 0903_2"),
          interestStartDate = Some(LocalDate.parse("2021-09-03")),
          debtItemOriginalDueDate = LocalDate.now(),
          IsInterestBearingCharge(true),
          UseChargeReference(false)
        )
      ),
      customerPostcodes = List(
        CustomerPostCode(
          PostCode("some postcode"),
          LocalDate.parse("2022-03-09")
        )
      ),
      regimeType = Some(SsttpRegimeType.SA)
    )
    val affordableQuoteResponse = AffordableQuoteResponse(
      LocalDateTime.parse("2025-01-13T10:15:30.975"),
      paymentPlans = List(
        AffordableQuotePaymentPlan(
          numberOfInstalments = 1,
          planDuration = Duration(1),
          planInterest = 1,
          totalDebt = 100,
          totalDebtIncInt = 100,
          collections = Collections(
            initialCollection = None,
            List(RegularCollection(dueDate = LocalDate.parse("2000-01-01"), amountDue = 1))
          ),
          instalments = List(
            AffordableQuoteInstalment(
              DebtItemChargeId("ChargeRef 0903_2"),
              dueDate = LocalDate.parse("2000-01-01"),
              amountDue = 1,
              instalmentNumber = 1,
              instalmentInterestAccrued = 100,
              instalmentBalance = 100,
              debtItemOriginalDueDate = LocalDate.parse("2000-01-01"),
              expectedPayment = 100
            )
          )
        )
      )
    )

    "return 200" when {
      "service returns success" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        (ttpQuoteService
          .getAffordableQuotes(_: AffordableQuotesRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(affordableQuotesRequest, *, *)
          .returning(TtppEnvelope(affordableQuoteResponse))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/self-serve/affordable-quotes")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[AffordableQuotesRequest](affordableQuotesRequest))

        val response: Future[Result] = controller.getAffordableQuotes()(fakeRequest)

        status(response) shouldBe Status.OK
        contentAsJson(response) shouldBe Json.toJson[AffordableQuoteResponse](
          affordableQuoteResponse
        )

      }
    }
    "return 500" when {
      "TTP returns a failure" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpConnector =
          ConnectorError(500, "Internal Server Error")

        (ttpQuoteService
          .getAffordableQuotes(_: AffordableQuotesRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(affordableQuotesRequest, *, *)
          .returning(
            TtppEnvelope(errorFromTtpConnector.asLeft[AffordableQuoteResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/self-serve/affordable-quotes")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[AffordableQuotesRequest](affordableQuotesRequest))

        val response: Future[Result] = controller.getAffordableQuotes()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
        contentAsJson(response) shouldBe Json.toJson[TtppErrorResponse](
          TtppErrorResponse(statusCode = 500, errorMessage = "Internal Server Error")
        )
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/charge-info" should {
    val chargeInfoRequest: ChargeInfoRequest = ChargeInfoRequest(
      channelIdentifier = ChargeInfoChannelIdentifier("Channel Identifier"),
      identifications = NonEmptyList.of(
        Identification(idType = IdType("id type 1"), idValue = IdValue("id value 1")),
        Identification(idType = IdType("id type 2"), idValue = IdValue("id value 2"))
      ),
      regimeType = SaOnlyRegimeType.SA
    )
    val chargeInfoResponse: ChargeInfoResponse = ChargeInfoResponseR2(
      processingDateTime = LocalDateTime.parse("2025-07-02T15:00:41.689"),
      identification = List(
        Identification(idType = IdType("ID_TYPE"), idValue = IdValue("ID_VALUE"))
      ),
      individualDetails = IndividualDetails(
        title = Some(Title("Mr")),
        firstName = Some(FirstName("Testnamefirst")),
        lastName = Some(LastName("Testnamelast")),
        dateOfBirth = Some(DateOfBirth(LocalDate.parse("1980-01-01"))),
        districtNumber = Some(DistrictNumber("1234")),
        customerType = CustomerType.ItsaMigtrated,
        transitionToCDCS = TransitionToCdcs(value = true)
      ),
      addresses = List(
        Address(
          addressType = AddressType("Address Type"),
          addressSource = AddressSource("ETMP"),
          addressLine1 = AddressLine1("Address Line 1"),
          addressLine2 = Some(AddressLine2("Address Line 2")),
          addressLine3 = Some(AddressLine3("Address Line 3")),
          addressLine4 = Some(AddressLine4("Address Line 4")),
          rls = Some(Rls(true)),
          contactDetails = Some(
            ContactDetails(
              telephoneNumber = Some(TelephoneNumber("telephone-number")),
              fax = Some(Fax("fax-number")),
              mobile = Some(Mobile("mobile-number")),
              emailAddress = Some(Email("email address")),
              emailSource = Some(EmailSource("email source"))
            )
          ),
          postCode = Some(ChargeInfoPostCode("AB12 3CD")),
          postcodeHistory = List(
            PostCodeInfo(addressPostcode = ChargeInfoPostCode("AB12 3CD"), postcodeDate = LocalDate.parse("2020-01-01"))
          )
        )
      ),
      customerSignals = Some(
        List(
          Signal(SignalType("Rls"), SignalValue("signal value"), Some("description")),
          Signal(SignalType("Welsh Language Signal"), SignalValue("signal value"), Some("description"))
        )
      ),
      chargeTypeAssessment = List(
        ChargeTypeAssessmentR2(
          debtTotalAmount = BigInt(1000),
          chargeReference = ChargeReference("CHARGE REFERENCE"),
          parentChargeReference = Some(ChargeInfoParentChargeReference("PARENT CHARGE REF")),
          mainTrans = MainTrans("2000"),
          charges = List(
            ChargeR2(
              taxPeriodFrom = TaxPeriodFrom(LocalDate.parse("2020-01-02")),
              taxPeriodTo = TaxPeriodTo(LocalDate.parse("2020-12-31")),
              chargeType = ChargeType("charge type"),
              mainType = MainType("main type"),
              subTrans = SubTrans("1000"),
              outstandingAmount = OutstandingAmount(BigInt(500)),
              dueDate = DueDate(LocalDate.parse("2021-01-31")),
              isInterestBearingCharge = Some(ChargeInfoIsInterestBearingCharge(true)),
              interestStartDate = Some(InterestStartDate(LocalDate.parse("2020-01-03"))),
              accruedInterest = AccruedInterest(BigInt(50)),
              chargeSource = ChargeInfoChargeSource("Source"),
              parentMainTrans = Some(ChargeInfoParentMainTrans("Parent Main Transaction")),
              tieBreaker = Some(TieBreaker("Tie Breaker")),
              saTaxYearEnd = Some(SaTaxYearEnd(LocalDate.parse("2020-04-05"))),
              creationDate = Some(CreationDate(LocalDate.parse("2025-07-02"))),
              originalChargeType = Some(OriginalChargeType("Original Charge Type")),
              locks = Some(
                List(
                  Lock(lockType = "Posting/Clearing", lockReason = "No Reallocation")
                )
              )
            )
          ),
          isInsolvent = IsInsolvent(false)
        )
      ),
      chargeTypesExcluded = ChargeTypesExcluded(false)
    )

    "return 200" when {
      "service returns" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.chargeInfoEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        (ttpeService
          .checkChargeInfo(_: ChargeInfoRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(chargeInfoRequest, *, *)
          .returning(TtppEnvelope(chargeInfoResponse))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-info")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[ChargeInfoRequest](chargeInfoRequest))

        val response: Future[Result] = controller.checkChargeInfo()(fakeRequest)

        status(response) shouldBe Status.OK
        contentAsJson(response) shouldBe Json.toJson[ChargeInfoResponse](
          chargeInfoResponse
        )
      }
    }
    "return 500" when {
      "TTPEligibility returns a failure" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.chargeInfoEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpeConnector =
          ConnectorError(500, "Internal Server Error")

        (ttpeService
          .checkChargeInfo(_: ChargeInfoRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(chargeInfoRequest, *, *)
          .returning(
            TtppEnvelope(errorFromTtpeConnector.asLeft[ChargeInfoResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-info")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[ChargeInfoRequest](chargeInfoRequest))

        val response: Future[Result] = controller.checkChargeInfo()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
        contentAsJson(response) shouldBe Json.toJson[TtppErrorResponse](
          TtppErrorResponse(statusCode = 500, errorMessage = "Internal Server Error")
        )
      }
    }

    "return 503" when {
      "if the charge-info endpoint is disabled" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.chargeInfoEndpointEnabled)
          .expects()
          .returning(false)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-info")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[ChargeInfoRequest](chargeInfoRequest))

        val response: Future[Result] = controller.checkChargeInfo()(fakeRequest)

        status(response) shouldBe Status.SERVICE_UNAVAILABLE
        contentAsJson(response) shouldBe Json.toJson[TtppErrorResponse](
          TtppErrorResponse(statusCode = 503, errorMessage = "/charge-info endpoint is not currently enabled")
        )
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/cancel" should {

    val ttpCancelRequest = TtpCancelRequest(
      identifications = NonEmptyList.of(
        Identification(idType = IdType("NINO"), idValue = IdValue("AB123456C"))
      ),
      paymentPlan = TtpCancelPaymentPlan(
        arrangementAgreedDate = ArrangementAgreedDate(LocalDate.parse("2025-01-01")),
        ttpEndDate = TtpEndDate(LocalDate.parse("2025-02-01")),
        frequency = FrequencyLowercase.Monthly,
        cancellationDate = CancellationDate(LocalDate.parse("2025-01-15")),
        initialPaymentDate = Some(InitialPaymentDate(LocalDate.parse("2025-01-05"))),
        initialPaymentAmount = Some(GbpPounds.createOrThrow(100.00))
      ),
      instalments = NonEmptyList.of(
        SaOnlyInstalment(
          dueDate = InstalmentDueDate(LocalDate.parse("2025-01-31")),
          amountDue = GbpPounds.createOrThrow(500.00)
        )
      ),
      channelIdentifier = ChannelIdentifier.Advisor,
      transitioned = Some(TransitionedIndicator(true))
    )

    val ttpCancelRequestR2 = TtpCancelRequestR2(
      identifications = NonEmptyList.of(
        Identification(idType = IdType("NINO"), idValue = IdValue("AB123456C"))
      ),
      paymentPlan = TtpCancelPaymentPlanR2(
        arrangementAgreedDate = Some(ArrangementAgreedDate(LocalDate.parse("2025-01-01"))),
        ttpEndDate = Some(TtpEndDate(LocalDate.parse("2025-02-01"))),
        frequency = Some(FrequencyLowercase.Monthly),
        cancellationDate = CancellationDate(LocalDate.parse("2025-01-15")),
        initialPaymentDate = Some(InitialPaymentDate(LocalDate.parse("2025-01-05"))),
        initialPaymentAmount = Some(GbpPounds.createOrThrow(100.00)),
        debtItemCharges = NonEmptyList.of(
          DebtItemChargeReference(
            debtItemChargeId = DebtItemChargeId("ETMP001"),
            chargeSource = ChargeSourceSAOnly.ETMP
          ),
          DebtItemChargeReference(
            debtItemChargeId = DebtItemChargeId("CESA001"),
            chargeSource = ChargeSourceSAOnly.CESA
          ),
          DebtItemChargeReference(
            debtItemChargeId = DebtItemChargeId("ETMP002"),
            chargeSource = ChargeSourceSAOnly.ETMP
          )
        )
      ),
      instalments = NonEmptyList.of(
        SaOnlyInstalment(
          dueDate = InstalmentDueDate(LocalDate.parse("2025-01-31")),
          amountDue = GbpPounds.createOrThrow(500.00)
        )
      ),
      channelIdentifier = ChannelIdentifier.Advisor,
      transitioned = Some(TransitionedIndicator(true))
    )

    val ttpCancelResponse = TtpCancelSuccessfulResponse(
      apisCalled = List(
        ApiStatus(
          name = ApiName("API1"),
          statusCode = ApiStatusCode(200),
          processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z")),
          errorResponse = None
        )
      ),
      processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z"))
    )

    "return 200" when {
      "service returns success" when {
        "r2 is disabled" in {

          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(false))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          (ttpFeedbackLoopService
            .cancelTtp(_: TtpCancelRequest)(
              _: ExecutionContext,
              _: HeaderCarrier
            ))
            .expects(ttpCancelRequest, *, *)
            .returning(TtppEnvelope(ttpCancelResponse))

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.toJson[TtpCancelRequest](ttpCancelRequest))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.OK
          contentAsJson(response) shouldBe Json.toJson[TtpCancelSuccessfulResponse](
            ttpCancelResponse
          )

        }

        "r2 is enabled" in {

          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(true))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          (ttpFeedbackLoopService
            .cancelTtpR2(_: TtpCancelRequestR2)(
              _: ExecutionContext,
              _: HeaderCarrier
            ))
            .expects(ttpCancelRequestR2, *, *)
            .returning(TtppEnvelope(ttpCancelResponse))

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.toJson[TtpCancelRequestR2](ttpCancelRequestR2))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.OK
          contentAsJson(response) shouldBe Json.toJson[TtpCancelSuccessfulResponse](
            ttpCancelResponse
          )

        }
      }
    }

    "return 400" when {
      "request body is in wrong format" when {
        "r2 is disabled" in {

          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(false))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val wrongFormattedBody = """{
          "identifications": [],
          "paymentPlan": {
            "arrangementAgreedDate": "invalid-date",
            "ttpEndDate": "2025-02-01",
            "frequency": "monthly"
          }
        }"""

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.parse(wrongFormattedBody))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.BAD_REQUEST
        }

        "r2 is enabled" in {

          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(true))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val wrongFormattedBody = """{
          "identifications": [],
          "paymentPlan": {
            "arrangementAgreedDate": "invalid-date",
            "ttpEndDate": "2025-02-01",
            "frequency": "monthly"
          }
        }"""

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.parse(wrongFormattedBody))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.BAD_REQUEST

        }
      }
    }

    "return 500" when {
      "service returns failure" when {
        "r2 is disabled" in {
          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(false))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val errorFromTtpService = ConnectorError(500, "Internal Service Error")
          (ttpFeedbackLoopService
            .cancelTtp(_: TtpCancelRequest)(
              _: ExecutionContext,
              _: HeaderCarrier
            ))
            .expects(ttpCancelRequest, *, *)
            .returning(
              TtppEnvelope(errorFromTtpService.asLeft[TtpCancelSuccessfulResponse])
            )

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.toJson[TtpCancelRequest](ttpCancelRequest))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.INTERNAL_SERVER_ERROR
          (contentAsJson(response) \ "errorMessage")
            .as[String] shouldBe "Internal Service Error"
        }

        "r2 is enabled" in {

          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.saRelease2Enabled).expects().returning(SaRelease2Enabled(true))

          (() => featureSwitch.cancelEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val errorFromTtpService = ConnectorError(500, "Internal Service Error")
          (ttpFeedbackLoopService
            .cancelTtpR2(_: TtpCancelRequestR2)(
              _: ExecutionContext,
              _: HeaderCarrier
            ))
            .expects(ttpCancelRequestR2, *, *)
            .returning(
              TtppEnvelope(errorFromTtpService.asLeft[TtpCancelSuccessfulResponse])
            )

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(Json.toJson[TtpCancelRequestR2](ttpCancelRequestR2))

          val response: Future[Result] = controller.cancelTtp()(fakeRequest)

          status(response) shouldBe Status.INTERNAL_SERVER_ERROR
          (contentAsJson(response) \ "errorMessage")
            .as[String] shouldBe "Internal Service Error"

        }
      }
    }

    "return 503" when {
      "the cancel endpoint is disabled" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.cancelEndpointEnabled)
          .expects()
          .returning(false)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/cancel")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[TtpCancelRequest](ttpCancelRequest))

        val response: Future[Result] = controller.cancelTtp()(fakeRequest)

        status(response) shouldBe Status.SERVICE_UNAVAILABLE
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "/cancel endpoint is not currently enabled"
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/inform" should {

    val cesaChargeRef = DebtItemChargeReference(DebtItemChargeId("some-cesa-id"), ChargeSourceSAOnly.CESA)
    val etmpChargeRef = DebtItemChargeReference(DebtItemChargeId("some-etmp-id"), ChargeSourceSAOnly.ETMP)

    val ttpInformRequest: TtpInformRequest =
      TtpInformRequest(
        identifications = NonEmptyList.of(
          Identification(idType = IdType("NINO"), idValue = IdValue("AB123456C"))
        ),
        paymentPlan = SaOnlyPaymentPlan(
          arrangementAgreedDate = ArrangementAgreedDate(LocalDate.parse("2025-01-01")),
          ttpEndDate = TtpEndDate(LocalDate.parse("2025-02-01")),
          frequency = FrequencyLowercase.Monthly,
          initialPaymentDate = Some(InitialPaymentDate(LocalDate.parse("2025-01-05"))),
          initialPaymentAmount = Some(GbpPounds.createOrThrow(100.00)),
          ddiReference = Some(DdiReference("TestDDIReference")),
          NonEmptyList.of(cesaChargeRef, etmpChargeRef)
        ),
        instalments = NonEmptyList.of(
          SaOnlyInstalment(
            dueDate = InstalmentDueDate(LocalDate.parse("2025-01-31")),
            amountDue = GbpPounds.createOrThrow(500.00)
          )
        ),
        channelIdentifier = ChannelIdentifier.Advisor,
        transitioned = Some(TransitionedIndicator(true))
      )

    val ttpInformResponse: TtpInformSuccessfulResponse = TtpInformSuccessfulResponse(
      apisCalled = List(
        ApiStatus(
          name = ApiName("API1"),
          statusCode = ApiStatusCode(200),
          processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z")),
          errorResponse = None
        )
      ),
      processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z"))
    )

    "return 200" in {
      (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

      (() => featureSwitch.informEndpointEnabled)
        .expects()
        .returning(true)

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
          e shouldBe ReadTimeToPayProxy.toEnrolment
          r shouldBe EmptyRetrieval
          true
        })
        .returning(Future.successful(()))

      (ttpFeedbackLoopService
        .informTtp(_: TtpInformRequest)(
          _: ExecutionContext,
          _: HeaderCarrier
        ))
        .expects(ttpInformRequest, *, *)
        .returning(TtppEnvelope(ttpInformResponse))

      val fakeRequest: FakeRequest[JsValue] =
        FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
          .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
          .withBody(Json.toJson(ttpInformRequest)(TtpInformRequest.format.writes(_)))

      val response: Future[Result] = controller.informTtp()(fakeRequest)

      status(response) shouldBe Status.OK
      contentAsJson(response) shouldBe Json.toJson[TtpInformSuccessfulResponse](
        ttpInformResponse
      )
    }

    "return 400" when {
      "request body is in wrong format" when {
        "a required field, channelIdentifier, is not provided" in {
          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.informEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val missingFieldsJson = Json.toJson(ttpInformRequest).as[JsObject] - "channelIdentifier"

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(missingFieldsJson)

          val response: Future[Result] = controller.informTtp()(fakeRequest)

          status(response) shouldBe Status.BAD_REQUEST
          contentAsJson(response) shouldBe Json.parse(
            """{
              |  "statusCode": 400,
              |  "errorMessage": "Invalid TtpInformRequest payload: Payload has a missing field or an invalid format. Field name: channelIdentifier. "
              |}
              |""".stripMargin
          )
        }

        "a required field that's an enum, chargeSource, is not provided" in {
          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.informEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val missingFieldsJson =
            Json.parse(
              """{
                |  "identifications": [
                |    {
                |      "idType": "NINO",
                |      "idValue": "AB123456C"
                |    }
                |  ],
                |  "paymentPlan": {
                |    "arrangementAgreedDate": "2025-05-01",
                |    "ttpEndDate": "2025-02-01",
                |    "frequency": "monthly",
                |    "initialPaymentDate": "2025-01-05",
                |    "initialPaymentAmount": 100,
                |    "ddiReference": "TestDDIReference",
                |    "debtItemCharges": [
                |      {
                |        "debtItemChargeId": "XW006559808862",
                |        "chargeSource": ""
                |      }
                |    ]
                |  },
                |  "instalments": [
                |    {
                |      "dueDate": "2025-01-31",
                |      "amountDue": 500
                |    }
                |  ],
                |  "channelIdentifier": "advisor",
                |  "transitioned": true
                |}
                |""".stripMargin
            )

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(missingFieldsJson)

          val response: Future[Result] = controller.informTtp()(fakeRequest)

          status(response) shouldBe Status.BAD_REQUEST
          contentAsJson(response) shouldBe Json.parse(
            """{
              |  "statusCode": 400,
              |  "errorMessage": "Invalid TtpInformRequest payload: Payload has a missing field or an invalid format. Field name: chargeSource. Valid enum value should be provided"
              |}
              |""".stripMargin
          )
        }

        "a field, arrangementAgreedDate, is in an incorrect format" in {
          (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

          (() => featureSwitch.informEndpointEnabled)
            .expects()
            .returning(true)

          (authConnector
            .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
              _: HeaderCarrier,
              _: ExecutionContext
            ))
            .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
              e shouldBe ReadTimeToPayProxy.toEnrolment
              r shouldBe EmptyRetrieval
              true
            })
            .returning(Future.successful(()))

          val requestWithInvalidArrangementDate: JsValue =
            Json.parse(
              """{
                |  "identifications": [
                |    {
                |      "idType": "NINO",
                |      "idValue": "AB123456C"
                |    }
                |  ],
                |  "paymentPlan": {
                |    "arrangementAgreedDate": "invalidDate",
                |    "ttpEndDate": "2025-02-01",
                |    "frequency": "monthly",
                |    "initialPaymentDate": "2025-01-05",
                |    "initialPaymentAmount": 100,
                |    "ddiReference": "TestDDIReference",
                |    "debtItemCharges": [
                |      {
                |        "debtItemChargeId": "some-cesa-id",
                |        "chargeSource": "CESA"
                |      },
                |      {
                |        "debtItemChargeId": "some-etmp-id",
                |        "chargeSource": "ETMP"
                |      }
                |    ]
                |  },
                |  "instalments": [
                |    {
                |      "dueDate": "2025-01-31",
                |      "amountDue": 500
                |    }
                |  ],
                |  "channelIdentifier": "advisor",
                |  "transitioned": true
                |}
                |""".stripMargin
            )

          val fakeRequest: FakeRequest[JsValue] =
            FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
              .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
              .withBody(requestWithInvalidArrangementDate)

          val response: Future[Result] = controller.informTtp()(fakeRequest)

          status(response) shouldBe Status.BAD_REQUEST
          contentAsJson(response) shouldBe Json.parse(
            """{
              |  "statusCode": 400,
              |  "errorMessage": "Invalid TtpInformRequest payload: Payload has a missing field or an invalid format. Field name: arrangementAgreedDate. Date format should be correctly provided"
              |}
              |""".stripMargin
          )
        }
      }
    }

    "return 500" when {
      "service returns failure" in {
        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.informEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpService = ConnectorError(500, "Internal Service Error")
        (ttpFeedbackLoopService
          .informTtp(_: TtpInformRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(ttpInformRequest, *, *)
          .returning(
            TtppEnvelope(errorFromTtpService.asLeft[TtpInformSuccessfulResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[TtpInformRequest](ttpInformRequest))

        val response: Future[Result] = controller.informTtp()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "Internal Service Error"
      }
    }

    "return 503" when {
      "the inform endpoint is disabled" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.informEndpointEnabled)
          .expects()
          .returning(false)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/inform")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[TtpInformRequest](ttpInformRequest))

        val response: Future[Result] = controller.informTtp()(fakeRequest)

        status(response) shouldBe Status.SERVICE_UNAVAILABLE
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "/inform endpoint is not currently enabled"
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/full-amend" should {
    val paymentPlan = SaOnlyPaymentPlan(
      arrangementAgreedDate = ArrangementAgreedDate(LocalDate.parse("2020-01-02")),
      ttpEndDate = TtpEndDate(LocalDate.parse("2020-02-04")),
      frequency = FrequencyLowercase.Weekly,
      initialPaymentDate = Some(InitialPaymentDate(LocalDate.parse("2020-04-06"))),
      initialPaymentAmount = Some(GbpPounds.createOrThrow(100.12)),
      ddiReference = Some(DdiReference("TestDDIReference")),
      debtItemCharges = NonEmptyList.of(
        DebtItemChargeReference(DebtItemChargeId("some-cesa-id"), ChargeSourceSAOnly.CESA),
        DebtItemChargeReference(DebtItemChargeId("some-etmp-id"), ChargeSourceSAOnly.ETMP)
      )
    )

    val ttpFullAmendRequestR2: FullAmendRequest = FullAmendRequest(
      NonEmptyList.of(
        Identification(
          idType = IdType("idtype"),
          idValue = IdValue("idvalue")
        )
      ),
      OriginalPaymentPlan(
        paymentPlan.arrangementAgreedDate,
        paymentPlan.ttpEndDate,
        paymentPlan.frequency,
        paymentPlan.initialPaymentDate,
        paymentPlan.initialPaymentAmount,
        paymentPlan.ddiReference,
        debtItemCharges = NonEmptyList.of(
          DebtItemChargeReference(
            DebtItemChargeId("One"),
            ChargeSourceSAOnly.CESA
          )
        )
      ),
      newPaymentPlan = NewPaymentPlan(
        paymentPlan.arrangementAgreedDate,
        paymentPlan.ttpEndDate,
        paymentPlan.frequency,
        paymentPlan.ddiReference,
        paymentPlan.initialPaymentDate,
        paymentPlan.initialPaymentAmount,
        debtItemCharges = NonEmptyList.of(
          NewDebtItemChargeReference(
            DebtItemChargeId("One"),
            ChargeSourceSAOnly.CESA,
            ChargeAmendment.Removed
          )
        )
      ),
      instalments = NonEmptyList.of(
        SaOnlyInstalment(
          dueDate = InstalmentDueDate(LocalDate.parse("2020-05-07")),
          amountDue = GbpPounds.createOrThrow(200.34)
        )
      ),
      channelIdentifier = ChannelIdentifier.SelfService,
      transitioned = TransitionedIndicator(true)
    )

    val ttpFullAmendResponse: TtpFullAmendSuccessfulResponse = TtpFullAmendSuccessfulResponse(
      apisCalled = List(
        ApiStatus(
          name = ApiName("API1"),
          statusCode = ApiStatusCode(200),
          processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z")),
          errorResponse = None
        )
      ),
      processingDateTime = ProcessingDateTimeInstant(Instant.parse("2025-01-01T12:00:00Z"))
    )

    "return 200" when {
      "service returns success" in {
        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.fullAmendEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        (ttpFeedbackLoopService
          .fullAmendTtp(_: FullAmendRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(ttpFullAmendRequestR2, *, *)
          .returning(TtppEnvelope(ttpFullAmendResponse))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/full-amend")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[FullAmendRequest](ttpFullAmendRequestR2))

        val response: Future[Result] = controller.fullAmendTtp()(fakeRequest)

        status(response) shouldBe Status.OK
        contentAsJson(response) shouldBe Json.toJson[TtpFullAmendSuccessfulResponse](
          ttpFullAmendResponse
        )
      }
    }

    "return 400" when {
      "request body is in wrong format" in {
        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.fullAmendEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/full-amend")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.obj("some-obj" -> "bad-string"))

        val response: Future[Result] = controller.fullAmendTtp()(fakeRequest)

        status(response) shouldBe Status.BAD_REQUEST
      }
    }

    "return 500" when {
      "service returns failure" in {
        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.fullAmendEndpointEnabled)
          .expects()
          .returning(true)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val errorFromTtpService = ConnectorError(500, "Internal Service Error")
        (ttpFeedbackLoopService
          .fullAmendTtp(_: FullAmendRequest)(
            _: ExecutionContext,
            _: HeaderCarrier
          ))
          .expects(ttpFullAmendRequestR2, *, *)
          .returning(
            TtppEnvelope(errorFromTtpService.asLeft[TtpFullAmendSuccessfulResponse])
          )

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/full-amend")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[FullAmendRequest](ttpFullAmendRequestR2))

        val response: Future[Result] = controller.fullAmendTtp()(fakeRequest)

        status(response) shouldBe Status.INTERNAL_SERVER_ERROR
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "Internal Service Error"
      }
    }

    "return 503" when {
      "the full amend endpoint is disabled" in {

        (() => featureSwitch.enrolmentAuthEnabled).expects().returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.fullAmendEndpointEnabled)
          .expects()
          .returning(false)

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/full-amend")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson[FullAmendRequest](ttpFullAmendRequestR2))

        val response: Future[Result] = controller.fullAmendTtp()(fakeRequest)

        status(response) shouldBe Status.SERVICE_UNAVAILABLE
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "/full-amend endpoint is not currently enabled"
      }
    }
  }

  "POST /individuals/time-to-pay-proxy/charge-migration" should {
    val chargeMigrationRequest: ChargeMigrationRequest =
      ChargeMigrationRequest(
        planId = "planId",
        migratedAt = Instant.parse("2026-07-08T13:49:51.123Z"),
        planCreationChannel = ChannelIdentifier.Advisor,
        chargeMigrations = List(
          ChargeMigration(
            originalChargeId = "chargeId01",
            replacementDebtItemChargeId = "chargeId02",
            replacementCharges = List(
              ReplacementCharge(
                parentMainTrans = Some("5330"),
                mainTrans = "5330",
                subTrans = "7006",
                originalDebtAmount = BigInt(5000),
                interestStartDate = Some(LocalDate.parse("2026-06-30")),
                paymentHistory = None
              )
            )
          )
        )
      )

    val chargeMigrationResponse: ChargeMigrationResponse =
      ChargeMigrationResponse(
        planId = "planId",
        processingDateTime = Instant.parse("2026-07-08T13:50:00Z")
      )

    "return 201 when charge migration succeeds" in {

      (() => featureSwitch.enrolmentAuthEnabled)
        .expects()
        .returning(EnrolmentAuthEnabled(true))

      (() => featureSwitch.chargeMigrationEnabled)
        .expects()
        .returning(ChargeMigrationEnabled(true))

      (authConnector
        .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
          _: HeaderCarrier,
          _: ExecutionContext
        ))
        .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
          e shouldBe ReadTimeToPayProxy.toEnrolment
          r shouldBe EmptyRetrieval
          true
        })
        .returning(Future.successful(()))

      (chargeMigrationService
        .chargeMigration(_: ChargeMigrationRequest)(
          _: ExecutionContext,
          _: HeaderCarrier
        ))
        .expects(
          chargeMigrationRequest,
          *,
          *
        )
        .returning(
          EitherT.rightT[Future, ProxyEnvelopeError](chargeMigrationResponse)
        )

      val fakeRequest: FakeRequest[JsValue] =
        FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-migration")
          .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
          .withBody(Json.toJson(chargeMigrationRequest))

      val response: Future[Result] =
        controller.chargeMigration(fakeRequest)

      status(response) shouldBe Status.CREATED
      contentAsJson(response) shouldBe Json.toJson(chargeMigrationResponse)
    }

    "return 400" when {
      "request body is in wrong format" in {
        (() => featureSwitch.enrolmentAuthEnabled)
          .expects()
          .returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.chargeMigrationEnabled)
          .expects()
          .returning(ChargeMigrationEnabled(true))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-migration")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.obj("some-obj" -> "bad-string"))

        val response: Future[Result] =
          controller.chargeMigration(fakeRequest)

        status(response) shouldBe Status.BAD_REQUEST
      }
    }

    "return 404" when {
      "the charge migration endpoint is disabled" in {

        (() => featureSwitch.enrolmentAuthEnabled)
          .expects()
          .returning(EnrolmentAuthEnabled(true))

        (() => featureSwitch.chargeMigrationEnabled)
          .expects()
          .returning(ChargeMigrationEnabled(false))

        (authConnector
          .authorise[Unit](_: Predicate, _: Retrieval[Unit])(
            _: HeaderCarrier,
            _: ExecutionContext
          ))
          .expects(where { (e: Predicate, r: Retrieval[Unit], _: HeaderCarrier, _: ExecutionContext) =>
            e shouldBe ReadTimeToPayProxy.toEnrolment
            r shouldBe EmptyRetrieval
            true
          })
          .returning(Future.successful(()))

        val fakeRequest: FakeRequest[JsValue] =
          FakeRequest("POST", "/individuals/time-to-pay-proxy/charge-migration")
            .withHeaders(CONTENT_TYPE -> MimeTypes.JSON)
            .withBody(Json.toJson(chargeMigrationRequest))

        val response: Future[Result] =
          controller.chargeMigration(fakeRequest)

        status(response) shouldBe Status.NOT_FOUND
        (contentAsJson(response) \ "errorMessage")
          .as[String] shouldBe "/charge-migration endpoint is not currently enabled"
      }
    }
  }
}
