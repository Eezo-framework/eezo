package io.eezo.http

import io.eezo.config.ConfigApp
import io.eezo.core.Dispatch.Usage
import io.eezo.http.cli.{Commands, Render, RenderJson}

/** The http layer's entry trait: the one an application on `eezo-http` alone extends.
  *
  * {{{
  * object Main extends HttpApp {
  *   override def routes: RouteTable = Routes.table()
  * }
  * }}}
  *
  * The layer is declarative. The application names its [[routes]], and every knob of the server is
  * an override beside [[port]]; nothing in user code calls `HttpServer.run`. `main` is inherited
  * from `Dispatch`: `sbt run` boots, `eezo dev` (the plugin's `eezoDev`, or `sbt "run dev"` without
  * the restart on save) serves with the listing and the reload client on, `eezo routes` prints the
  * table, `eezo config` lists the variables `application.conf` names, and any other first argument
  * is unknown. The database layer's commands do not exist here: an application that needs them
  * depends on `eezo` and extends `EezoApp`, which stacks both layers.
  *
  * [[serve]] is the only call site of `HttpServer.run` in the entry traits, so [[boot]] and `dev`
  * see the same overrides. Both are virtual hooks the umbrella overrides: [[program]] to run `boot`
  * under the database, [[devServer]] to run the drift check first.
  *
  * Both start only after `ConfigApp` has read the application's Config, when the build names one:
  * the read wraps the `dev` arm here and not [[devServer]], so the umbrella's override, with its
  * `Database` and its drift check, runs after the read too and never for a refused one. The `dev`
  * arm alone prints that read's report as the `config` marker, on a good read and on a refusal,
  * since a refused child prints nothing else the dev console could open its pane on; `run` never
  * does, so a deployment prints no variable name.
  */
trait HttpApp extends ConfigApp {

  /** The route table, usually `Routes.table()` from the sbt plugin's generated object. Abstract: an
    * http layer is its routes, and an application without any is a mistake.
    */
  def routes: RouteTable

  /** Where [[boot]]'s default and the `dev` command serve. */
  def port: Int = 8080

  /** The local IP address or hostname to listen on in both boot and dev. None listens on all
    * interfaces. Use `Some("127.0.0.1")` for IPv4 loopback only.
    */
  def host: Option[String] = HttpConfig.DefaultHost

  /** The request body cap, and the WebSocket text message cap with it. */
  def maxBodySize: Long = HttpConfig.DefaultMaxBodySize

  /** The key the session cookie is signed with. `EEZO_SECRET` by default. The sbt plugin's dev loop
    * sets it to one secret per sbt session, so a restart on edit keeps the developer signed in. A
    * run outside that loop with nothing set gets a throwaway announced at WARNING, so that `hello`
    * runs with no configuration and a deployment that forgot is told. Read once, when [[serve]]
    * boots.
    */
  def secret: Secret = Secret.fromEnv()

  /** How the application's own failures are answered: a partial function from what a handler threw
    * to the problem the client sees. What it does not cover, the boundary answers as 500.
    */
  def problems: PartialFunction[Throwable, Problem] = HttpConfig.DefaultProblems

  /** The frame every HTML reply comes back in, the derived pages, the login page and the error page
    * included. eezo's plain one unless the application names its own here, which is the one place a
    * frame can be chosen, so that no route has to remember to ask for it.
    */
  def layout: Layout = Layout.plain

  /** The application. The default serves [[routes]] on [[port]], which is what makes the minimal
    * application one override and nothing else. Override it for anything more: background work,
    * another setup, no server at all.
    */
  def boot(): Unit = serve(routes)

  /** Routes the framework itself contributes, appended to whatever table [[serve]] is given so that
    * every caller, `boot`'s default, a user's own `serve` in an overridden `boot`, `dev`, serves
    * them without knowing they exist. Here it is the asset route, the catch all under `/assets`,
    * which serves the files under `assets/` in the jar, the stylesheet the sbt plugin builds among
    * them; `eezo-live`'s `LiveApp` adds the live socket and its client script, and `EezoApp` mixes
    * that in. Appended, so the user's table keeps winning any path both name; they show in the boot
    * listing (they are served, and the listing does not lie) but not in `eezo routes`, which is the
    * user's table.
    */
  protected def frameworkRoutes: Seq[Route] = Seq(Assets.route)

  /** The only caller of `HttpServer.run`: boots the server on this trait's overrides and blocks
    * until it stops. `dev` turns the listing and the reload client on.
    */
  protected final def serve(table: RouteTable, dev: Boolean = false): Unit =
    HttpServer.run(port, table ++ RouteTable(frameworkRoutes), httpConfig(dev))

  private[http] final def httpConfig(dev: Boolean): HttpConfig =
    HttpConfig(
      maxBodySize,
      dev,
      problems,
      secret,
      layout,
      markers = dev && DevMarkers.enabled,
      host = host
    )

  /** What `dev` serves. The umbrella overrides it to run the drift check first and serve the drift
    * page when the check blocks.
    */
  protected def devServer(): Unit = serve(routes, dev = true)

  /** What `sbt run` does on this layer alone: [[boot]], under nothing. The umbrella overrides it to
    * run the same `boot` under the database layer's lifecycle, the way it overrides [[devServer]].
    * No `override` here, deliberately: see `Dispatch.program`.
    */
  protected def program(): Unit = boot()

  override protected def commands: PartialFunction[List[String], Int] = ({
    case "dev" :: flags =>
      reporting(flags)(report =>
        if (DevMarkers.enabledIn(environment)) println(DevMarkers.line("config", report.json))
      )(devServer())
    case "routes" :: flags =>
      val result = Commands.routes(routes)
      emit(flags)(RenderJson.routes(result), Render.routes(result))
      0
  }: PartialFunction[List[String], Int]) orElse super.commands

  override protected def usage: List[Usage] = List(
    Usage("dev", "serve with the route listing and the reload client on"),
    Usage("routes", "the mounted table, with boot's warnings")
  ) ++ super.usage
}
