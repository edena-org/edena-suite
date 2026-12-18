package org.edena.scripting

import org.edena.scripting.ScriptOutcome._
import org.graalvm.polyglot.{Context, ResourceLimits, Value}
import org.graalvm.polyglot.proxy.ProxyExecutable
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.Json

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * The eval outcome, time limits, cancelling and ending evals, closing a pool and the context
 * sandbox settings. The pools are created without Guice (GraalScriptPools), i.e. without Akka.
 */
class GraalScriptPoolControlTest extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private implicit val ec: ExecutionContext = ExecutionContext.global

  private val js = GraalScriptPools.js(GraalPoolConfig(poolSize = Some(1), description = Some("control test")))
  private val py = GraalScriptPools.python(GraalPoolConfig(poolSize = Some(1), description = Some("control test")))
  private val pools = Seq("js" -> js, "python" -> py)

  override def afterAll(): Unit = {
    pools.foreach(_._2.close())
    super.afterAll()
  }

  private def hostFunction(f: Seq[Value] => AnyRef): ProxyExecutable =
    new ProxyExecutable { override def execute(args: Value*): AnyRef = f(args) }

  private def counter(count: AtomicInteger) = hostFunction { _ => count.incrementAndGet(); null }

  private def timed[A](f: => A): (A, Long) = {
    val start = System.currentTimeMillis()
    val result = f
    (result, System.currentTimeMillis() - start)
  }

  private def loop(language: String) = if (language == "js") "while (true) {}" else "while True:\n    pass"

  // ------------------------------------------------------------------------------ outcomes

  "eval" should "return the value as Succeeded" in {
    js.eval("1 + 2") shouldBe Succeeded("3")
    py.eval("1 + 2") shouldBe Succeeded("3")
    js.evalJson("JSON.stringify({a: 1})") shouldBe Succeeded(Json.obj("a" -> 1))
    py.evalJson("json.dumps({'a': 1})") shouldBe Succeeded(Json.obj("a" -> 1))
  }

  it should "return a script error with its line in the given code" in {
    js.eval("let a = 1;\nnull.x;") match {
      case ScriptError(message, location) =>
        message should include("Cannot read property")
        location.map(_.line) shouldBe Some(2)
      case other => fail(s"unexpected $other")
    }
    py.eval("a = 1\nNone.x") match {
      case ScriptError(message, location) =>
        message should include("AttributeError")
        location.map(_.line) shouldBe Some(2)
      case other => fail(s"unexpected $other")
    }
  }

  it should "count lines from the given code when JSON bindings add lines before it" in {
    val bindings = Map("record" -> """{"a": 1}""", "other" -> """[1, 2]""")
    js.eval("let a = record.a;\nlet b = 2;\nnull.x;", bindings) match {
      case ScriptError(_, location) => location.map(_.line) shouldBe Some(3)
      case other                    => fail(s"unexpected $other")
    }
    py.eval("a = record['a']\nb = 2\nNone.x", bindings) match {
      case ScriptError(_, location) => location.map(_.line) shouldBe Some(3)
      case other                    => fail(s"unexpected $other")
    }
  }

  it should "locate an error raised in a function by the line in the given code" in {
    py.eval("def f():\n    return None.x\n\nf()") match {
      case ScriptError(_, location) => location.map(_.line) shouldBe Some(2)
      case other                    => fail(s"unexpected $other")
    }
    js.eval("function f() {\n  return null.x;\n}\nf();") match {
      case ScriptError(_, location) => location.map(_.line) shouldBe Some(2)
      case other                    => fail(s"unexpected $other")
    }
  }

  it should "locate a syntax error" in {
    py.eval("a = 1\nb = = 2") match {
      case ScriptError(message, location) =>
        message should include("SyntaxError")
        location.map(_.line) shouldBe Some(2)
      case other => fail(s"unexpected $other")
    }
    js.eval("let a = 1;\nlet b = ;") match {
      case ScriptError(message, _) => message should include("SyntaxError")
      case other                   => fail(s"unexpected $other")
    }
  }

  it should "return a host function's exception as a HostError" in pools.foreach { case (language, pool) =>
    val boom = hostFunction(_ => throw new IllegalArgumentException("boom"))
    pool.eval("fail()", Map("fail" -> boom)) match {
      case HostError(_, cause) => cause.getMessage shouldBe "boom"
      case other               => fail(s"$language: unexpected $other")
    }
    pool.eval("1") shouldBe Succeeded("1")
  }

  it should "return a non-JSON result of evalJson as a script error" in {
    js.evalJson("'not json'") shouldBe a[ScriptError]
    py.evalJson("'not json'") shouldBe a[ScriptError]
  }

  it should "keep the Either API's messages" in {
    js.evalToString("null.x").left.toOption.get should include("Script execution error (language js)")
    py.evalToString("None.x").left.toOption.get should include("Script execution error (language python)")
    js.evalToString("1 + 1") shouldBe Right("2")
  }

  // ------------------------------------------------------------------------------ time limits

  "A time limit" should "stop an endless loop, and the pool should go on with a new context" in pools.foreach {
    case (language, pool) =>
      val (outcome, ms) = timed(pool.eval(loop(language), options = EvalOptions(timeout = Some(500.millis))))
      outcome shouldBe TimedOut(500.millis)
      ms should be < 15000L
      pool.eval("1 + 1") shouldBe Succeeded("2")
  }

  it should "stop a Python sleep" in {
    val (outcome, ms) = timed(py.eval("import time\ntime.sleep(60)", options = EvalOptions(timeout = Some(500.millis))))
    outcome shouldBe TimedOut(500.millis)
    ms should be < 15000L
    py.eval("1") shouldBe Succeeded("1")
  }

  it should "stop a JS eval waiting for a promise that never settles" in {
    val (outcome, ms) = timed(js.eval("new Promise(() => {})", options = EvalOptions(timeout = Some(500.millis))))
    outcome shouldBe TimedOut(500.millis)
    ms should be < 15000L
    js.eval("1") shouldBe Succeeded("1")
  }

  it should "not affect an eval that finishes in time" in pools.foreach { case (_, pool) =>
    pool.eval("1 + 1", options = EvalOptions(timeout = Some(30.seconds))) shouldBe Succeeded("2")
  }

  it should "stop an isolated eval" in pools.foreach { case (language, pool) =>
    pool.eval(loop(language), options = EvalOptions(isolated = true, timeout = Some(500.millis))) shouldBe TimedOut(500.millis)
    pool.eval("1") shouldBe Succeeded("1")
  }

  it should "come from the pool's config, also for the Either API" in {
    val limited = GraalScriptPools.js(GraalPoolConfig(poolSize = Some(1), evalTimeout = Some(300.millis)))
    try {
      limited.eval("while (true) {}") shouldBe TimedOut(300.millis)
      limited.evalToString("while (true) {}").left.toOption.get should include("timed out")
      limited.eval("while (true) {}", options = EvalOptions(timeout = Some(100.millis))) shouldBe TimedOut(100.millis)
      limited.evalToString("1 + 1") shouldBe Right("2")
    } finally limited.close()
  }

  // ------------------------------------------------------------------------------ cancel and end

  "ScriptRun.cancel" should "stop a running eval from another thread" in pools.foreach { case (language, pool) =>
    val run = new ScriptRun
    val canceller = Future { Thread.sleep(300); run.cancel("by the test") }
    pool.eval(loop(language), options = EvalOptions(run = Some(run))) shouldBe Cancelled("by the test")
    Await.result(canceller, 10.seconds) shouldBe true
    run.stopReason shouldBe Some(Cancelled("by the test"))
    pool.eval("1") shouldBe Succeeded("1")
  }

  it should "keep an eval cancelled before it starts from running" in pools.foreach { case (_, pool) =>
    val calls = new AtomicInteger(0)
    val run = new ScriptRun
    run.cancel("early") shouldBe true
    pool.eval("mark()", Map("mark" -> counter(calls)), EvalOptions(run = Some(run))) shouldBe Cancelled("early")
    calls.get() shouldBe 0
  }

  it should "be a no-op after the eval finished" in {
    val run = new ScriptRun
    js.eval("1", options = EvalOptions(run = Some(run))) shouldBe Succeeded("1")
    run.cancel() shouldBe false
    run.stopReason shouldBe None
  }

  "A ScriptRun" should "serve one eval only" in {
    val run = new ScriptRun
    js.eval("1", options = EvalOptions(run = Some(run))) shouldBe Succeeded("1")
    js.eval("1", options = EvalOptions(run = Some(run))) shouldBe a[Failed]
    js.eval("1") shouldBe Succeeded("1")
  }

  "ScriptRun.end" should "end the eval from inside a host call, past the script's try/catch" in pools.foreach {
    case (language, pool) =>
      for (isolated <- Seq(true, false)) {
        val calls = new AtomicInteger(0)
        val run = new ScriptRun
        val suspend = hostFunction { _ => run.end("suspended at a call"); null }
        val code =
          if (language == "js")
            "try { suspend(); mark(); } catch (e) { mark(); } finally { mark(); }\nmark();"
          else
            "try:\n    suspend()\n    mark()\nexcept BaseException:\n    mark()\nfinally:\n    mark()\nmark()"

        pool.eval(code, Map("suspend" -> suspend, "mark" -> counter(calls)), EvalOptions(isolated = isolated, run = Some(run))) shouldBe
          Ended("suspended at a call")
        withClue(s"$language, isolated = $isolated: statements run after the end: ") { calls.get() shouldBe 0 }
        pool.eval("1 + 1") shouldBe Succeeded("2")
      }
  }

  it should "work in a deny-all context" in pools.foreach { case (language, pool) =>
    // the default config: no host access, no IO; a ProxyExecutable binding is still callable
    val run = new ScriptRun
    val values = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val emit = hostFunction { args => values.add(args.head.asString()); null }
    val suspend = hostFunction { _ => run.end("waiting"); null }
    val code = if (language == "js") "emit('a'); suspend(); emit('b');" else "emit('a')\nsuspend()\nemit('b')"
    pool.eval(code, Map("emit" -> emit, "suspend" -> suspend), EvalOptions(isolated = true, run = Some(run))) shouldBe
      Ended("waiting")
    values.toArray.toSeq shouldBe Seq("a")
  }

  // ------------------------------------------------------------------------------ resource limits

  "ResourceLimits" should "be reset at every eval, and a limit hit replace the context" in {
    val limits = ResourceLimits.newBuilder().statementLimit(5000, null).build()
    val limited = GraalScriptPools.js(
      GraalPoolConfig(poolSize = Some(1)),
      extendContextBuilder = Some((builder: Context#Builder, _: Int) => { builder.resourceLimits(limits); () })
    )
    try {
      val someStatements = "let s = 0; for (let i = 0; i < 1000; i++) { s += i; } s"
      (1 to 10).foreach(_ => limited.eval(someStatements) shouldBe Succeeded("499500"))
      limited.eval("while (true) {}") shouldBe a[LimitExceeded]
      limited.eval(someStatements) shouldBe Succeeded("499500")
    } finally limited.close()
  }

  // ------------------------------------------------------------------------------ close

  "close" should "cancel the running evals and make the next evals fail at once" in {
    val pools = Seq(
      "js" -> GraalScriptPools.js(GraalPoolConfig(poolSize = Some(2))),
      "python" -> GraalScriptPools.python(GraalPoolConfig(poolSize = Some(1)))
    )
    pools.foreach { case (language, pool) =>
      val running = Future(pool.eval(loop(language)))
      Thread.sleep(500)
      val (_, closeMs) = timed(pool.close())
      closeMs should be < 20000L
      Await.result(running, 20.seconds) shouldBe Cancelled("the script pool was closed")
      pool.isClosed shouldBe true

      val (afterClose, ms) = timed(pool.eval("1"))
      afterClose shouldBe a[Failed]
      ms should be < 1000L
      an[IllegalStateException] should be thrownBy pool.evalToString("1")
      pool.close() // idempotent
    }
  }

  it should "not hang on a GraalPy context whose close waits for a refused thread" in {
    // a refused threading.Thread start leaves GraalPy's context close waiting forever (24.2)
    val pool = GraalScriptPools.python(GraalPoolConfig(poolSize = Some(2)))
    pool.eval(
      "import threading\nt = threading.Thread(target=lambda: None)\nt.start()"
    ) shouldBe a[ScriptError]
    val closing = Future(pool.close())
    val (_, closeMs) = timed(Await.result(closing, 60.seconds))
    pool.isClosed shouldBe true
    info(s"close took $closeMs ms")
    closeMs should be < 30000L
  }

  // ------------------------------------------------------------------------------ sandbox

  private val hostLookup = Map(
    "js" -> "typeof Java === 'undefined' ? 'no Java' : String(Java.type('java.lang.String'))",
    "python" -> "import java\nstr(java.type('java.lang.String'))"
  )
  private val startThread = "import threading\nt = threading.Thread(target=lambda: None)\nt.start()\nt.join()\n'started'"

  "The default sandbox" should "deny host class lookup and threads" in {
    js.eval(hostLookup("js")) shouldBe Succeeded("no Java")
    py.eval(hostLookup("python")) match {
      case ScriptError(message, _) => message should include("host lookup is not allowed")
      case other                   => fail(s"unexpected $other")
    }
    py.eval(startThread) match {
      case ScriptError(message, _) => message should include("Creating threads is not allowed")
      case other                   => fail(s"unexpected $other")
    }
  }

  it should "hold against allowAllAccess(true) in extendContextBuilder" in {
    val allowAll = Some((builder: Context#Builder, _: Int) => { builder.allowAllAccess(true); () })
    val jsAll = GraalScriptPools.js(GraalPoolConfig(poolSize = Some(1)), extendContextBuilder = allowAll)
    val pyAll = GraalScriptPools.python(GraalPoolConfig(poolSize = Some(1)), extendContextBuilder = allowAll)
    try {
      jsAll.eval(hostLookup("js")) shouldBe Succeeded("no Java")
      pyAll.eval(hostLookup("python")) shouldBe a[ScriptError]
      pyAll.eval(startThread) shouldBe a[ScriptError]
    } finally Seq(jsAll, pyAll).foreach(_.close())
  }

  it should "be opened by the config's flags" in {
    val config = GraalPoolConfig(poolSize = Some(1), allowHostClassLookup = true, allowCreateThread = true)
    val jsOpen = GraalScriptPools.js(config)
    val pyOpen = GraalScriptPools.python(config)
    try {
      jsOpen.eval(hostLookup("js")) match {
        case Succeeded(value) => value should include("java.lang.String")
        case other            => fail(s"unexpected $other")
      }
      pyOpen.eval(hostLookup("python")) match {
        case Succeeded(value) => value should include("java.lang.String")
        case other            => fail(s"unexpected $other")
      }
      pyOpen.eval(startThread) shouldBe Succeeded("started")
    } finally Seq(jsOpen, pyOpen).foreach(_.close())
  }
}
