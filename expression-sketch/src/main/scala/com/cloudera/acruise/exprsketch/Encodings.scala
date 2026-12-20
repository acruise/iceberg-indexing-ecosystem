//noinspection ScalaWeakerAccess
package com.cloudera.acruise.exprsketch

import java.time.{Instant, LocalDate}

// Figure "One function ... in three encodings" of docs/proposals/stored-expressions-paper.tex.
// The figure prints the signatures; the bodies here exist so that the signatures are checked.

final case class BadZone(id: String)

object ZioForm:
  import zio.*

  // ZIO: requirement, error and result are parameters of one type.
  def localDay(ts: Instant): ZIO[Tz, BadZone, LocalDate] =
    ZIO.serviceWith[Tz](tz => LocalDate.ofInstant(ts, tz.id))
  val now: ZIO[Any, Nothing, Instant] = Clock.instant
  val today: ZIO[Tz, BadZone, LocalDate] = now.flatMap(localDay)

object CatsConcrete:
  import cats.data.{EitherT, Kleisli}
  import cats.effect.IO

  // cats-effect, concrete: IO has one parameter, and the others are supplied by transformers.
  type App[A] = Kleisli[[X] =>> EitherT[IO, BadZone, X], Tz, A]
  def localDay(ts: Instant): App[LocalDate] =
    Kleisli(tz => EitherT.rightT(LocalDate.ofInstant(ts, tz.id)))

object CatsTagless:
  import cats.Monad
  import cats.effect.Clock
  import cats.mtl.{Ask, Raise}
  import cats.syntax.all.*

  // cats-effect, tagless final: each capability is a constraint on F.
  def localDay[F[_]: Monad](ts: Instant)(using Ask[F, Tz], Raise[F, BadZone]): F[LocalDate] =
    Ask[F, Tz].ask.map(tz => LocalDate.ofInstant(ts, tz.id))
  def today[F[_]: {Monad, Clock}](using Ask[F, Tz], Raise[F, BadZone]): F[LocalDate] =
    Clock[F].realTimeInstant.flatMap(localDay[F])
