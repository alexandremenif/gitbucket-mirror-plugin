package io.github.gitbucket.mirror

import java.io.File
import java.net.{CookieManager, ServerSocket, URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.http.HttpRequest.BodyPublishers
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths, StandardCopyOption}
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.apache.commons.io.FileUtils
import org.json4s._
import org.json4s.jackson.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scala.util.Using

/** Runs the GitBucket release WAR with the assembled plugin and checks the mirror routes over HTTP. */
class MirrorSpec extends AnyFunSuite with BeforeAndAfterAll {

  private implicit val formats: Formats = DefaultFormats

  private var server: GitBucketProcess = _
  private def password(user: String) = if (user == "root") "root" else s"$user-pw"

  private def api(method: String, path: String, user: String, body: String = ""): Response =
    server.send(server.apiClient, method, path, body, "application/json", Some(user -> password(user)))

  private def mirrorBody(
    owner: String,
    repository: String,
    name: String,
    remoteUrl: String,
    remotePassword: Option[String] = None
  ): String = {
    val passwordField = remotePassword.fold("")(p => s""""remotePassword":"$p",""")
    s"""{"username":"$owner","repositoryName":"$repository","name":"$name","remoteUrl":"$remoteUrl",$passwordField"enabled":false}"""
  }

  private def createMirror(user: String, owner: String, repository: String, body: String): Int = {
    val res = api("POST", s"/api/v3/repos/$owner/$repository/mirrors", user, body)
    assert(res.status == 201, res.body)
    (res.json \ "id").extract[Int]
  }

  private def mirrorIds(user: String, owner: String, repository: String): List[Int] = {
    val res = api("GET", s"/api/v3/repos/$owner/$repository/mirrors", user)
    assert(res.status == 200, res.body)
    res.json.children.map(m => (m \ "id").extract[Int])
  }

  private def createRepository(owner: String, name: String, autoInit: Boolean = true): Unit = {
    val res = api("POST", "/api/v3/user/repos", owner, s"""{"name":"$name","private":true,"auto_init":$autoInit}""")
    assert(res.status < 300, res.body)
  }

  /** A new mirror of alice's private repository that pushes to her a-target repository. */
  private def newAliceMirror(): Int =
    createMirror("alice", "alice", "a-private", mirrorBody("alice", "a-private", "a-mirror", aliceRemote, Some(password("alice"))))
  private def aliceRemote = s"http://alice@127.0.0.1:${server.port}/git/alice/a-target.git"

  override def beforeAll(): Unit = {
    server = new GitBucketProcess()
    for (user <- Seq("alice", "bob", "carol")) {
      val res = api(
        "POST",
        "/api/v3/admin/users",
        "root",
        s"""{"login":"$user","password":"${password(user)}","email":"$user@example.com"}"""
      )
      assert(res.status == 200, res.body)
    }
    createRepository("alice", "a-private")
    createRepository("alice", "a-target", autoInit = false)
    createRepository("bob", "b-repo")
  }

  override def afterAll(): Unit = if (server != null) server.close()

  test("a mirror can't be read through another repository") {
    val aliceMirror = newAliceMirror()
    assert(api("GET", s"/api/v3/repos/bob/b-repo/mirrors/$aliceMirror", "bob").status == 404)
  }

  test("a mirror can't be changed through another repository") {
    val aliceMirror = newAliceMirror()
    val body = mirrorBody("alice", "a-private", "changed", "https://example.com/x.git")
    assert(api("PUT", s"/api/v3/repos/bob/b-repo/mirrors/$aliceMirror", "bob", body).status == 404)
    val res = api("GET", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice")
    assert((res.json \ "name").extract[String] == "a-mirror")
  }

  test("a mirror can't be run through another repository") {
    val aliceMirror = newAliceMirror()
    assert(api("PUT", s"/api/v3/repos/bob/b-repo/mirrors/$aliceMirror/status", "bob").status == 404)
  }

  test("a mirror can't be deleted through another repository") {
    val aliceMirror = newAliceMirror()
    assert(api("DELETE", s"/api/v3/repos/bob/b-repo/mirrors/$aliceMirror", "bob").status == 404)
    assert(api("GET", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice").status == 200)
  }

  test("the edit page shows only mirrors of its repository") {
    val aliceMirror = newAliceMirror()
    val bob = server.signIn("bob", password("bob"))
    assert(server.send(bob, "GET", s"/bob/b-repo/mirrors/$aliceMirror/edit").status == 404)
  }

  test("a new mirror belongs to the repository in the URL") {
    val body = mirrorBody("alice", "a-private", "b-mirror", "https://example.com/x.git")
    val res = api("POST", "/api/v3/repos/bob/b-repo/mirrors", "bob", body)
    assert(res.status == 201, res.body)
    assert((res.json \ "username").extract[String] == "bob")
    assert((res.json \ "repositoryName").extract[String] == "b-repo")
    assert(!mirrorIds("alice", "alice", "a-private").contains((res.json \ "id").extract[Int]))
  }

  test("the remote URL must use http, https, ssh or git") {
    val aliceMirror = newAliceMirror()
    for (url <- Seq("file:///tmp/x.git", "/tmp/x.git", "ftp://example.com/x.git", "not a url")) {
      val res = api("POST", "/api/v3/repos/alice/a-private/mirrors", "alice", mirrorBody("alice", "a-private", "m", url))
      assert(res.status == 400, s"$url: ${res.status}")
    }
    for (url <- Seq("https://example.com/x.git", "http://example.com/x.git", "ssh://git@example.com/x.git")) {
      val id = createMirror("alice", "alice", "a-private", mirrorBody("alice", "a-private", "m", url))
      assert(api("DELETE", s"/api/v3/repos/alice/a-private/mirrors/$id", "alice").status == 204)
    }
    val update = mirrorBody("alice", "a-private", "a-mirror", "file:///tmp/x.git")
    assert(api("PUT", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice", update).status == 400)
  }

  test("the password is not returned") {
    val aliceMirror = newAliceMirror()
    val one = api("GET", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice")
    assert(one.status == 200)
    assert(one.json \ "remotePassword" == JNothing)
    assert(!api("GET", "/api/v3/repos/alice/a-private/mirrors", "alice").body.contains("remotePassword"))
    val alice = server.signIn("alice", password("alice"))
    val page = server.send(alice, "GET", s"/alice/a-private/mirrors/$aliceMirror/edit")
    assert(page.status == 200)
    assert(!page.body.contains(password("alice")))
  }

  test("a mirror pushes to its remote, also after an update without the password") {
    val aliceMirror = newAliceMirror()
    def run(label: String): Unit = {
      val res = api("PUT", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror/status", "alice")
      assert(res.status == 200, res.body)
      assert((res.json \ "successful").extract[Boolean], s"$label: ${res.body}")
    }
    run("first push")
    assert(api("GET", "/api/v3/repos/alice/a-target/branches", "alice").json.children.nonEmpty)

    val update = mirrorBody("alice", "a-private", "a-mirror-2", aliceRemote)
    assert(api("PUT", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice", update).status == 200)
    run("after the update")
  }

  test("a new remote URL doesn't keep the stored password") {
    val aliceMirror = newAliceMirror()
    val otherUrl = aliceRemote.replace("127.0.0.1", "localhost")
    val update = mirrorBody("alice", "a-private", "a-mirror", otherUrl)
    assert(api("PUT", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror", "alice", update).status == 200)
    val res = api("PUT", s"/api/v3/repos/alice/a-private/mirrors/$aliceMirror/status", "alice")
    assert(res.status == 200, res.body)
    assert(!(res.json \ "successful").extract[Boolean], res.body)
  }

  test("a transferred repository keeps its mirrors") {
    createRepository("bob", "b-moved")
    val id = createMirror("bob", "bob", "b-moved", mirrorBody("bob", "b-moved", "m", "https://example.com/x.git"))
    val root = server.signIn("root", "root")
    val res = server.send(root, "POST", "/bob/b-moved/settings/transfer", "newOwner=carol", Form)
    assert(res.status == 302, res.body)
    assert(mirrorIds("carol", "carol", "b-moved").contains(id))
  }

  private val Form = "application/x-www-form-urlencoded"
}

case class Response(status: Int, body: String) {
  def json: JValue = parse(body)
}

/** GitBucket release WAR in a child JVM with its own home directory and the plugin under test. */
class GitBucketProcess extends AutoCloseable {

  val port: Int = Using.resource(new ServerSocket(0))(_.getLocalPort)
  private val baseUrl = s"http://127.0.0.1:$port"
  private val home = Files.createTempDirectory("gitbucket-mirror-test-").toFile
  private val log = new File(home, "gitbucket.out")

  private val process: Process = {
    val plugins = new File(home, "plugins")
    plugins.mkdirs()
    val jar = new File(sys.props("mirror.pluginJar"))
    Files.copy(jar.toPath, new File(plugins, jar.getName).toPath)
    val java = Paths.get(sys.props("java.home"), "bin", "java").toString
    new ProcessBuilder(
      java,
      "-Xmx512m",
      "-jar",
      war().getAbsolutePath,
      s"--gitbucket.home=$home",
      s"--port=$port",
      "--host=127.0.0.1"
    ).redirectErrorStream(true).redirectOutput(log).start()
  }

  val apiClient: HttpClient = HttpClient.newHttpClient()

  waitUntilUp()

  def signIn(user: String, password: String): HttpClient = {
    val client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()
    val form = s"userName=${enc(user)}&password=${enc(password)}"
    val res = send(client, "POST", "/signin", form, "application/x-www-form-urlencoded")
    require(res.status == 302, s"sign-in of $user: ${res.status}")
    client
  }

  def send(
    client: HttpClient,
    method: String,
    path: String,
    body: String = "",
    contentType: String = "application/json",
    basicAuth: Option[(String, String)] = None
  ): Response = {
    val builder = HttpRequest
      .newBuilder(URI.create(baseUrl + path))
      .method(method, if (body.isEmpty) BodyPublishers.noBody() else BodyPublishers.ofString(body))
    if (body.nonEmpty) builder.header("Content-Type", contentType)
    basicAuth.foreach { case (user, password) =>
      val token = Base64.getEncoder.encodeToString(s"$user:$password".getBytes(UTF_8))
      builder.header("Authorization", s"Basic $token")
    }
    val res = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    Response(res.statusCode, res.body)
  }

  override def close(): Unit = {
    process.destroy()
    if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
    FileUtils.deleteQuietly(home)
  }

  private def enc(s: String) = URLEncoder.encode(s, UTF_8)

  private def waitUntilUp(): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
    var up = false
    while (!up) {
      if (!process.isAlive || System.nanoTime() > deadline) {
        val out = if (log.exists) Files.readString(log.toPath) else ""
        close()
        throw new IllegalStateException(s"GitBucket did not start:\n${out.takeRight(4000)}")
      }
      up = scala.util.Try(send(apiClient, "GET", "/api/v3/").status < 500).getOrElse(false)
      if (!up) Thread.sleep(500)
    }
  }

  /** `GITBUCKET_WAR`, or the release WAR of `gitbucketVersion`, downloaded once into target/. */
  private def war(): File = sys.env.get("GITBUCKET_WAR").map(new File(_)).getOrElse {
    val version = sys.props("mirror.gitbucketVersion")
    val file = new File(sys.props("mirror.warDir"), s"gitbucket-$version.war")
    if (!file.exists) {
      val part = new File(file.getPath + ".part")
      val url = s"https://github.com/gitbucket/gitbucket/releases/download/$version/gitbucket.war"
      val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
      val res = client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofFile(part.toPath))
      require(res.statusCode == 200, s"$url: ${res.statusCode}")
      Files.move(part.toPath, file.toPath, StandardCopyOption.REPLACE_EXISTING)
    }
    file
  }
}
