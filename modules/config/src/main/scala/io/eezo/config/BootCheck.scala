package io.eezo.config

private[eezo] trait BootCheck {
  def apply(env: Map[String, String]): Either[List[String], () => Unit]
}

private[eezo] object BootCheck {

  val none: BootCheck = _ => Right(() => ())

  def ofLogin: BootCheck = named("io.eezo.auth.LoginBootCheck$").getOrElse(none)

  private[config] def named(objectClass: String): Option[BootCheck] =
    loaded(objectClass).map(_.getField("MODULE$").get(null).asInstanceOf[BootCheck])

  private def loaded(objectClass: String): Option[Class[?]] =
    try Some(Config.loader.loadClass(objectClass))
    catch { case _: ClassNotFoundException => None }
}
