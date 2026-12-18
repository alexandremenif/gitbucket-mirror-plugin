package io.github.gitbucket.mirror.controller

import gitbucket.core.controller.ControllerBase
import gitbucket.core.model.Profile.profile.blockingApi._
import gitbucket.core.service.{AccountService, RepositoryService}
import gitbucket.core.servlet.Database
import gitbucket.core.util.OwnerAuthenticator
import io.github.gitbucket.mirror.model.Mirror
import io.github.gitbucket.mirror.service.MirrorService
import org.scalatra.{Ok, _}
import scala.util.Try

import org.slf4j.LoggerFactory

class MirrorApiController extends ControllerBase
  with AccountService
  with MirrorService
  with OwnerAuthenticator
  with RepositoryService {

  private val db = Database()

  private val logger = LoggerFactory.getLogger(classOf[MirrorApiController])

  delete("/api/v3/repos/:owner/:repository/mirrors/:id") (ownerOnly { repository =>

    db.withTransaction { implicit session =>
      val deleted = params.getAs[Int]("id").exists(deleteMirror(repository.owner, repository.name, _))

      if (deleted) NoContent() else NotFound()
    }
  })

  get("/api/v3/repos/:owner/:repository/mirrors") (ownerOnly { repository =>
    db.withSession { implicit session =>
      findMirrorsByRepository(repository.owner, repository.name).map(withoutPassword)
    }
  })

  get("/api/v3/repos/:owner/:repository/mirrors/:id") (ownerOnly { repository =>
    db.withSession { implicit session =>
      params.getAs[Int]("id")
        .flatMap(mirrorId => getMirror(repository.owner, repository.name, mirrorId))
        .map { mirror => Ok(withoutPassword(mirror)) }
        .getOrElse(NotFound())
    }
  })

  post("/api/v3/repos/:owner/:repository/mirrors") (ownerOnly { repository =>
    db.withTransaction { implicit session =>
      Try(parsedBody.extract[Mirror])
        .fold(
          error => {
            logger.error(error.getMessage)
            BadRequest(error)
          },
          body => if (!isValidRemoteUrl(body.remoteUrl)) BadRequest(Map("message" -> InvalidRemoteUrlMessage)) else {
            val mirror = insertMirror(body.copy(id = None, username = repository.owner, repositoryName = repository.name))
            val location = s"${context.path}/api/v3/${repository.owner}/${repository.name}/mirrors/${mirror.id.get}"

            Created(withoutPassword(mirror), Map("location" -> location))
          }
      )
    }
  })

  put("/api/v3/repos/:owner/:repository/mirrors/:id") (ownerOnly { repository =>
    db.withTransaction { implicit session =>
      val result = for {
        mirrorId <- params.getAs[Int]("id").toRight(NotFound())
        stored <- getMirror(repository.owner, repository.name, mirrorId).toRight(NotFound())
        body <- Try(parsedBody.extract[Mirror]).fold[Either[ActionResult, Mirror]](
          error => {
            logger.error(error.getMessage)
            Left(BadRequest(error))
          },
          Right(_)
        )
        _ <- Either.cond(isValidRemoteUrl(body.remoteUrl), (), BadRequest(Map("message" -> InvalidRemoteUrlMessage)))
        mirror <- updateMirror(
          body.copy(
            id = Some(mirrorId),
            username = repository.owner,
            repositoryName = repository.name,
            remotePassword = body.remotePassword.filter(_.nonEmpty).orElse(keptPassword(stored, body.remoteUrl))
          )
        ).toRight(NotFound())
      } yield Ok(withoutPassword(mirror))

      result.merge
    }
  })

  put("/api/v3/repos/:owner/:repository/mirrors/:id/status") (ownerOnly { repository =>
    db.withTransaction { implicit session =>
      val status = for {
        mirrorId <- params.getAs[Int]("id")
        mirror <- getMirror(repository.owner, repository.name, mirrorId)
      } yield executeMirrorUpdate(mirror)

      status
        .map(Ok(_))
        .getOrElse(NotFound())
    }
  })

  /** The password is write-only: it is never sent back to the client. */
  private def withoutPassword(mirror: Mirror): Mirror = mirror.copy(remotePassword = None)

  /** An update without a password keeps the stored one, but only for the same remote URL. */
  private def keptPassword(stored: Mirror, remoteUrl: String): Option[String] =
    stored.remotePassword.filter(_ => stored.remoteUrl == remoteUrl)
}
