/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.client

import java.util.Optional

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import akka.NotUsed
import akka.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import akka.javasdk.CommandException
import akka.javasdk.agent.task.Task
import akka.javasdk.agent.task.TaskAttachment
import akka.javasdk.agent.task.TaskEntity
import akka.javasdk.agent.task.TaskException
import akka.javasdk.agent.task.TaskNotification
import akka.javasdk.agent.task.TaskRule
import akka.javasdk.agent.task.TaskState
import akka.javasdk.agent.task.TaskStatus
import akka.javasdk.agent.task.TaskTemplate
import akka.javasdk.impl.agent.task.TaskNotFoundCommandException
import akka.javasdk.impl.serialization.Serializer
import akka.runtime.sdk.spi._
import akka.stream.SystemMaterializer
import akka.stream.scaladsl.Source
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

object TaskClientImplSpec {
  case class TestResult(value: String, score: Int)
  case class OtherResult(title: String, summary: String)

  case class RecordedCommand(methodName: String, payload: BytesPayload) {
    def payloadAs[T](implicit ct: reflect.ClassTag[T], serializer: Serializer): T =
      serializer.fromBytes(ct.runtimeClass.asInstanceOf[Class[T]], payload)
  }

  class TestResultRule extends TaskRule[TestResult] {
    override def onComplete(result: TestResult): TaskRule.Result =
      if (result.value == null || result.value.isEmpty)
        new TaskRule.Result.Rejected("value must not be empty")
      else if (result.score < 10)
        new TaskRule.Result.Rejected("score must be >= 10, was " + result.score)
      else
        new TaskRule.Result.Accepted()
  }

  class NoBannedContentRule extends TaskRule[TestResult] {
    override def onComplete(result: TestResult): TaskRule.Result =
      if (result.value != null && result.value.contains("banned"))
        new TaskRule.Result.Rejected("value must not contain banned content")
      else
        new TaskRule.Result.Accepted()
  }
}

class TaskClientImplSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with ScalaFutures {
  import TaskClientImplSpec._

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds, interval = 100.millis)

  private implicit val ec: ExecutionContext = system.executionContext
  private val materializer = SystemMaterializer(system).materializer

  private implicit val serializer: Serializer = {
    val s = new Serializer()
    s.registerTypeHints(classOf[TaskNotification.Completed])
    s.registerTypeHints(classOf[TaskNotification.ResultRejected])
    s.registerTypeHints(classOf[TaskNotification.Failed])
    s.registerTypeHints(classOf[TaskNotification.Cancelled])
    s
  }

  private val TEST_TASK: Task[TestResult] = Task
    .name("Test task")
    .description("A test task")
    .resultConformsTo(classOf[TestResult])

  private val STRING_TASK: Task[String] = Task
    .name("String task")
    .description("A string task")

  private def taskState(
      status: TaskStatus,
      result: String = null,
      failureReason: String = null,
      ruleClassNames: java.util.List[String] = Seq.empty[String].asJava): TaskState =
    new TaskState(
      "test-task",
      "Test task",
      "description",
      "instructions",
      status,
      classOf[TestResult].getName,
      Optional.ofNullable(result),
      Optional.ofNullable(failureReason),
      Seq.empty[String].asJava,
      Optional.empty(),
      Seq.empty[TaskAttachment].asJava,
      Seq.empty[String].asJava,
      ruleClassNames,
      Optional.empty())

  private def entityReplyFor(state: TaskState): EntityReply =
    new EntityReply(serializer.toBytes(state), SpiMetadata.empty, None)

  private def entityReplyFor(notification: TaskNotification): EntityReply =
    new EntityReply(serializer.toBytes(notification), SpiMetadata.empty, None)

  private def rejectedNotification: TaskNotification =
    new TaskNotification.ResultRejected(
      "test-task",
      "test-task",
      classOf[TestResultRule].getName,
      "score must be >= 10")

  private def successReply: EntityReply =
    new EntityReply(BytesPayload.empty, SpiMetadata.empty, None)

  /** Mock EntityClient that records commands and responds to GetState. */
  private class MockEntityClient(stateResponse: TaskState, notificationSource: Source[EntityReply, _] = Source.never)
      extends EntityClient {

    val commands: mutable.Buffer[RecordedCommand] = mutable.Buffer.empty

    override def send(request: EntityRequest): Future[EntityReply] = {
      commands += RecordedCommand(request.methodName, request.payload)
      request.methodName match {
        case "GetState" => Future.successful(entityReplyFor(stateResponse))
        case _          => Future.successful(successReply)
      }
    }

    override def notificationStream(request: EntityRequest): Source[EntityReply, NotUsed] =
      notificationSource.mapMaterializedValue(_ => NotUsed)

    def lastCommand: RecordedCommand = commands.last
  }

  /** Mock EntityClient that records commands and replies to each with the given error. */
  private class ErrorEntityClient(error: CommandException) extends EntityClient {

    val commands: mutable.Buffer[RecordedCommand] = mutable.Buffer.empty

    override def send(request: EntityRequest): Future[EntityReply] = {
      commands += RecordedCommand(request.methodName, request.payload)
      Future.successful(new EntityReply(BytesPayload.empty, SpiMetadata.empty, Some(serializer.toBytes(error))))
    }

    override def notificationStream(request: EntityRequest): Source[EntityReply, NotUsed] =
      Source.never[EntityReply].mapMaterializedValue(_ => NotUsed)
  }

  private def mockComponentClients(entityClient: EntityClient): ComponentClients =
    new ComponentClients {
      override def eventSourcedEntityClient: EntityClient = entityClient
      override def keyValueEntityClient: EntityClient = null
      override def workFlowClient: EntityClient = null
      override def workflowClient: WorkflowClient = null
      override def viewClient: ViewClient = null
      override def timedActionClient: TimedActionClient = null
      override def timerClient: TimerClient = null
      override def agentClient: AgentClient = null
      override def autonomousAgentClient: AutonomousAgentClient = null
      override def objectStorage: SpiObjectStorage = null
      override def decisionModelClient: SpiDecisionModelClient = null
    }

  private def createClient(
      entityClient: EntityClient,
      defaultExpireAfter: Option[java.time.Duration] = None): TaskClientImpl =
    new TaskClientImpl(
      "test-task",
      mockComponentClients(entityClient),
      serializer,
      None,
      materializer,
      defaultExpireAfter)

  private def resultFuture(client: TaskClientImpl): Future[TestResult] =
    client.resultAsync(TEST_TASK).asScala

  private def inProgressClientWithNotification(): (Promise[EntityReply], Future[TestResult]) = {
    val notificationPromise = Promise[EntityReply]()
    val client =
      createClient(mockEntityClient(taskState(TaskStatus.IN_PROGRESS), Source.future(notificationPromise.future)))
    (notificationPromise, resultFuture(client))
  }

  private def mockEntityClient(
      stateResponse: TaskState,
      notificationSource: Source[EntityReply, _] = Source.never): MockEntityClient =
    new MockEntityClient(stateResponse, notificationSource)

  private def failedWith[E <: TaskException](future: Future[TestResult])(implicit tag: reflect.ClassTag[E]): E =
    future.failed.futureValue match {
      case e: E  => e
      case other => fail(s"Expected ${tag.runtimeClass.getSimpleName} but got ${other.getClass.getName}")
    }

  "TaskClientImpl createAsync" should {

    "send Create command with task definition" in {
      val mock = mockEntityClient(taskState(TaskStatus.PENDING))
      val client = createClient(mock)

      val taskId = client.createAsync(TEST_TASK.instructions("do something")).asScala.futureValue
      taskId shouldBe "test-task"

      val createCmd = mock.commands.find(_.methodName == "Create").get
      val request = createCmd.payloadAs[TaskEntity.CreateRequest]
      request.name() shouldBe "Test task"
      request.description() shouldBe "A test task"
      request.instructions() shouldBe "do something"
    }

    "send the expiry of the task, else the default, else none" in {
      def sentExpireAfter(task: Task[TestResult], defaultExpireAfter: Option[java.time.Duration]) = {
        val mock = mockEntityClient(taskState(TaskStatus.PENDING))
        createClient(mock, defaultExpireAfter).createAsync(task).asScala.futureValue
        mock.commands.find(_.methodName == "Create").get.payloadAs[TaskEntity.CreateRequest].expireAfter()
      }
      val tenMinutes = java.time.Duration.ofMinutes(10)
      val oneHour = java.time.Duration.ofHours(1)

      sentExpireAfter(TEST_TASK.expireAfter(tenMinutes), Some(oneHour)) shouldBe tenMinutes
      sentExpireAfter(TEST_TASK.expireAfter(tenMinutes), None) shouldBe tenMinutes
      sentExpireAfter(TEST_TASK, Some(oneHour)) shouldBe oneHour
      sentExpireAfter(TEST_TASK, None) shouldBe null
    }

    "return the id when the task already exists" in {
      val client = createClient(new ErrorEntityClient(new CommandException("Task already exists")))

      client.createAsync(TEST_TASK.instructions("do something")).asScala.futureValue shouldBe "test-task"
    }
  }

  "TaskClientImpl assignAsync" should {

    "send Assign command with assignee" in {
      val mock = mockEntityClient(taskState(TaskStatus.PENDING))
      val client = createClient(mock)

      client.assignAsync("reviewer@example.com").asScala.futureValue

      val assignCmd = mock.commands.find(_.methodName == "Assign").get
      val assignee = assignCmd.payloadAs[String]
      assignee shouldBe "reviewer@example.com"
    }
  }

  "TaskClientImpl completeAsync" should {

    "send Complete command with typed result serialized as JSON" in {
      val mock = mockEntityClient(taskState(TaskStatus.ASSIGNED))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("done", 42)).asScala.futureValue

      val completeCmd = mock.commands.find(_.methodName == "Complete").get
      val resultJson = completeCmd.payloadAs[String]
      resultJson should include("\"value\":\"done\"")
      resultJson should include("\"score\":42")
    }

    "send Complete command with string result directly" in {
      val mock = mockEntityClient(taskState(TaskStatus.ASSIGNED))
      val client = createClient(mock)

      client.completeAsync(STRING_TASK, "plain text result").asScala.futureValue

      val completeCmd = mock.commands.find(_.methodName == "Complete").get
      val resultJson = completeCmd.payloadAs[String]
      resultJson shouldBe "plain text result"
    }
  }

  "TaskClientImpl failAsync" should {

    "send Fail command with reason" in {
      val mock = mockEntityClient(taskState(TaskStatus.ASSIGNED))
      val client = createClient(mock)

      client.failAsync("not good enough").asScala.futureValue

      val failCmd = mock.commands.find(_.methodName == "Fail").get
      val reason = failCmd.payloadAs[String]
      reason shouldBe "not good enough"
    }
  }

  "TaskClientImpl cancelAsync" should {

    "send Cancel command with reason" in {
      val mock = mockEntityClient(taskState(TaskStatus.PENDING))
      val client = createClient(mock)

      client.cancelAsync("no longer needed").asScala.futureValue

      val cancelCmd = mock.commands.find(_.methodName == "Cancel").get
      cancelCmd.payloadAs[String] shouldBe "no longer needed"
    }
  }

  "TaskClientImpl deleteAsync" should {

    "send Delete command" in {
      val mock = mockEntityClient(taskState(TaskStatus.COMPLETED))
      val client = createClient(mock)

      client.deleteAsync().asScala.futureValue

      mock.commands.map(_.methodName) shouldBe Seq("Delete")
    }
  }

  "TaskClientImpl getAsync" should {

    "return task snapshot with typed result" in {
      val mock =
        mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}"""))
      val client = createClient(mock)

      val snapshot = client.getAsync(TEST_TASK).asScala.futureValue
      snapshot.status() shouldBe TaskStatus.COMPLETED
      val result = snapshot.result().orElseThrow()
      result.value shouldBe "done"
      result.score shouldBe 42
    }

    "return task snapshot with empty result when pending" in {
      val mock = mockEntityClient(taskState(TaskStatus.PENDING))
      val client = createClient(mock)

      val snapshot = client.getAsync(TEST_TASK).asScala.futureValue
      snapshot.status() shouldBe TaskStatus.PENDING
      snapshot.result().isEmpty shouldBe true
    }

    "return task snapshot with failure reason" in {
      val mock = mockEntityClient(taskState(TaskStatus.FAILED, failureReason = "something broke"))
      val client = createClient(mock)

      val snapshot = client.getAsync(TEST_TASK).asScala.futureValue
      snapshot.status() shouldBe TaskStatus.FAILED
      snapshot.failureReason().orElseThrow() shouldBe "something broke"
    }

    "throw TypeMismatch when task definition name does not match" in {
      val otherTask: Task[TestResult] = Task
        .name("Other task")
        .description("A different task")
        .resultConformsTo(classOf[TestResult])

      val mock =
        mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}"""))
      val client = createClient(mock)

      val ex = client.getAsync(otherTask).asScala.failed.futureValue
      ex shouldBe a[TaskException.TypeMismatch]
      ex.getMessage should include("Other task")
      ex.getMessage should include("Test task")
    }

    "throw TypeMismatch when result type does not match" in {
      val otherTask: Task[OtherResult] = Task
        .name("Test task") // same name, different result type
        .description("A different task")
        .resultConformsTo(classOf[OtherResult])

      val mock =
        mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}"""))
      val client = createClient(mock)

      val ex = client.getAsync(otherTask).asScala.failed.futureValue
      ex shouldBe a[TaskException.TypeMismatch]
      ex.getMessage should include(classOf[OtherResult].getName)
      ex.getMessage should include(classOf[TestResult].getName)
    }
  }

  "TaskClientImpl resultAsync" should {

    "return result for already completed task" in {
      val client =
        createClient(mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}""")))

      val result = resultFuture(client).futureValue
      result.value shouldBe "done"
      result.score shouldBe 42
    }

    "throw TaskException.Failed for already failed task" in {
      val client = createClient(mockEntityClient(taskState(TaskStatus.FAILED, failureReason = "something broke")))

      val ex = failedWith[TaskException.Failed](resultFuture(client))
      ex.reason() shouldBe "something broke"
      ex.taskId() shouldBe "test-task"
    }

    "throw TaskException.Cancelled for already cancelled task" in {
      val client =
        createClient(mockEntityClient(taskState(TaskStatus.CANCELLED, failureReason = "no longer needed")))

      val ex = failedWith[TaskException.Cancelled](resultFuture(client))
      ex.reason() shouldBe "no longer needed"
    }

    "return result via notification when task completes after subscription" in {
      val (notificationPromise, future) = inProgressClientWithNotification()

      Thread.sleep(200)
      future.isCompleted shouldBe false

      notificationPromise.success(
        entityReplyFor(
          new TaskNotification.Completed("test-task", "test-task", """{"value":"via notification","score":7}""")))

      val result = future.futureValue
      result.value shouldBe "via notification"
      result.score shouldBe 7
    }

    "throw TaskException.Failed via notification when task fails after subscription" in {
      val (notificationPromise, future) = inProgressClientWithNotification()

      notificationPromise.success(
        entityReplyFor(new TaskNotification.Failed("test-task", "test-task", "failed via notification")))

      val ex = failedWith[TaskException.Failed](future)
      ex.reason() shouldBe "failed via notification"
    }

    "throw TaskException.Cancelled via notification when task is cancelled after subscription" in {
      val (notificationPromise, future) = inProgressClientWithNotification()

      notificationPromise.success(
        entityReplyFor(new TaskNotification.Cancelled("test-task", "test-task", "cancelled via notification")))

      val ex = failedWith[TaskException.Cancelled](future)
      ex.reason() shouldBe "cancelled via notification"
    }

    "keep waiting after a ResultRejected notification and return the result of the next Completed notification" in {
      val client = createClient(
        mockEntityClient(
          taskState(TaskStatus.IN_PROGRESS),
          Source(
            List(
              entityReplyFor(rejectedNotification),
              entityReplyFor(
                new TaskNotification.Completed("test-task", "test-task", """{"value":"retried","score":50}"""))))))

      val result = resultFuture(client).futureValue
      result.value shouldBe "retried"
      result.score shouldBe 50
    }

    "keep waiting after a ResultRejected notification and throw TaskException.Failed for the next Failed notification" in {
      val client = createClient(
        mockEntityClient(
          taskState(TaskStatus.IN_PROGRESS),
          Source(
            List(
              entityReplyFor(rejectedNotification),
              entityReplyFor(new TaskNotification.Failed("test-task", "test-task", "max iterations reached"))))))

      val ex = failedWith[TaskException.Failed](resultFuture(client))
      ex.reason() shouldBe "max iterations reached"
    }

    "return the result of the next Completed notification for a task that is already RESULT_REJECTED" in {
      val client = createClient(
        mockEntityClient(
          taskState(TaskStatus.RESULT_REJECTED),
          Source.single(entityReplyFor(
            new TaskNotification.Completed("test-task", "test-task", """{"value":"retried","score":50}""")))))

      val result = resultFuture(client).futureValue
      result.value shouldBe "retried"
    }

    "throw TypeMismatch when task definition name does not match for already completed task" in {
      val otherTask: Task[TestResult] = Task
        .name("Other task")
        .description("A different task")
        .resultConformsTo(classOf[TestResult])

      val client =
        createClient(mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}""")))

      val ex = client.resultAsync(otherTask).asScala.failed.futureValue
      ex shouldBe a[TaskException.TypeMismatch]
      ex.getMessage should include("Other task")
      ex.getMessage should include("Test task")
    }

    "throw TypeMismatch when result type does not match for already completed task" in {
      val otherTask: Task[OtherResult] = Task
        .name("Test task")
        .description("A different task")
        .resultConformsTo(classOf[OtherResult])

      val client =
        createClient(mockEntityClient(taskState(TaskStatus.COMPLETED, result = """{"value":"done","score":42}""")))

      val ex = client.resultAsync(otherTask).asScala.failed.futureValue
      ex shouldBe a[TaskException.TypeMismatch]
      ex.getMessage should include(classOf[OtherResult].getName)
      ex.getMessage should include(classOf[TestResult].getName)
    }

    "throw TypeMismatch when task definition name does not match for in-progress task" in {
      val otherTask: Task[TestResult] = Task
        .name("Other task")
        .description("A different task")
        .resultConformsTo(classOf[TestResult])

      val notificationPromise = Promise[EntityReply]()
      val client =
        createClient(mockEntityClient(taskState(TaskStatus.IN_PROGRESS), Source.future(notificationPromise.future)))

      val ex = client.resultAsync(otherTask).asScala.failed.futureValue
      ex shouldBe a[TaskException.TypeMismatch]
      ex.getMessage should include("Other task")
      ex.getMessage should include("Test task")
    }
  }

  "TaskClientImpl completeAsync with rules" should {

    val ruleNames = Seq(classOf[TestResultRule].getName).asJava

    "complete when rule accepts" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = ruleNames))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("good", 50)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("Complete")
      mock.commands.map(_.methodName) should not contain "Fail"
    }

    "reject when value is empty" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = ruleNames))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("", 50)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("RejectResult")
      mock.commands.map(_.methodName) should not contain "Complete"
      val request = mock.commands.find(_.methodName == "RejectResult").get.payloadAs[TaskEntity.RejectResultRequest]
      request.reason() shouldBe "value must not be empty"
    }

    "reject when score is below threshold" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = ruleNames))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("ok", 5)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("RejectResult")
      mock.commands.map(_.methodName) should not contain "Complete"
      val request = mock.commands.find(_.methodName == "RejectResult").get.payloadAs[TaskEntity.RejectResultRequest]
      request.reason() shouldBe "score must be >= 10, was 5"
    }

    "proceed normally when no rules are defined" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("done", 42)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("Complete")
    }

    val bothRules =
      Seq(classOf[TestResultRule].getName, classOf[NoBannedContentRule].getName).asJava

    "complete when all rules accept" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = bothRules))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("good", 50)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("Complete")
      mock.commands.map(_.methodName) should not contain "RejectResult"
    }

    "reject when first rule rejects" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = bothRules))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("ok", 5)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("RejectResult")
      val request = mock.commands.find(_.methodName == "RejectResult").get.payloadAs[TaskEntity.RejectResultRequest]
      request.reason() shouldBe "score must be >= 10, was 5"
    }

    "reject when second rule rejects" in {
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = bothRules))
      val client = createClient(mock)

      client.completeAsync(TEST_TASK, new TestResult("banned stuff", 50)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("RejectResult")
      val request = mock.commands.find(_.methodName == "RejectResult").get.payloadAs[TaskEntity.RejectResultRequest]
      request.reason() shouldBe "value must not contain banned content"
    }
  }

  "TaskClientImpl for a task that does not exist" should {

    def notFoundClient(): TaskClientImpl =
      createClient(new ErrorEntityClient(new TaskNotFoundCommandException()))

    def notFound(future: Future[_]): TaskException.NotFound =
      future.failed.futureValue match {
        case e: TaskException.NotFound => e
        case other                     => fail(s"Expected TaskException.NotFound but got ${other.getClass.getName}")
      }

    def assertNotFound(future: Future[_]): Unit = {
      val ex = notFound(future)
      ex.taskId() shouldBe "test-task"
      ex.reason() shouldBe "Task [test-task] does not exist"
    }

    "fail createAsync with NotFound" in {
      assertNotFound(notFoundClient().createAsync(TEST_TASK.instructions("do something")).asScala)
    }

    "fail getAsync with NotFound" in {
      assertNotFound(notFoundClient().getAsync(TEST_TASK).asScala)
    }

    "fail assignAsync with NotFound" in {
      assertNotFound(notFoundClient().assignAsync("reviewer@example.com").asScala)
    }

    "fail completeAsync with NotFound" in {
      assertNotFound(notFoundClient().completeAsync(TEST_TASK, new TestResult("done", 42)).asScala)
    }

    "fail failAsync with NotFound" in {
      assertNotFound(notFoundClient().failAsync("not good enough").asScala)
    }

    "fail cancelAsync with NotFound" in {
      assertNotFound(notFoundClient().cancelAsync("no longer needed").asScala)
    }

    "fail resultAsync with NotFound" in {
      assertNotFound(resultFuture(notFoundClient()))
    }

    "fail with another CommandException as it is" in {
      val client = createClient(new ErrorEntityClient(new CommandException("Task can only be assigned when PENDING")))

      val ex = client.assignAsync("reviewer@example.com").asScala.failed.futureValue
      ex.getClass shouldBe classOf[CommandException]
      ex.getMessage shouldBe "Task can only be assigned when PENDING"
    }

    "decode the not found error reply as TaskNotFoundCommandException" in {
      val decoded = serializer.json.exceptionFromBytes(serializer.toBytes(new TaskNotFoundCommandException()))
      decoded shouldBe a[TaskNotFoundCommandException]
      decoded.getMessage shouldBe "Task does not exist"
    }
  }

  "TaskTemplate with rules" should {

    "carry rules through to resolved task" in {
      val template = TaskTemplate
        .define("Templated task")
        .description("A templated task")
        .resultConformsTo(classOf[TestResult])
        .instructionTemplate("Process {item}")
        .rules(classOf[TestResultRule])

      val task = template.params(java.util.Map.of("item", "something"))

      task.ruleClasses().asScala should have size 1
      task.ruleClasses().asScala.head shouldBe classOf[TestResultRule]
    }

    "enforce rules on completion of template-resolved task" in {
      val template = TaskTemplate
        .define("Test task")
        .description("A test task")
        .resultConformsTo(classOf[TestResult])
        .instructionTemplate("Process {item}")
        .rules(classOf[TestResultRule])

      val task = template.params(java.util.Map.of("item", "something"))
      val ruleNames = task.ruleClasses().asScala.map(_.getName).asJava
      val mock = mockEntityClient(taskState(TaskStatus.IN_PROGRESS, ruleClassNames = ruleNames))
      val client = createClient(mock)

      client.completeAsync(task, new TestResult("ok", 5)).asScala.futureValue

      mock.commands.map(_.methodName) should contain("RejectResult")
      val request = mock.commands.find(_.methodName == "RejectResult").get.payloadAs[TaskEntity.RejectResultRequest]
      request.reason() shouldBe "score must be >= 10, was 5"
    }
  }
}
