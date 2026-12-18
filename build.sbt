name := "gitbucket-mirror-plugin"
organization := "io.github.gitbucket"
version := "1.4.1"
scalaVersion := "2.13.18"
gitbucketVersion := "4.48.0"

scalacOptions ++= Seq("-unchecked", "-deprecation", "-feature")
libraryDependencies ++= Seq(
  "com.jcraft"                      % "jsch"                          % "0.1.55",
  // Same JGit version as GitBucket 4.48.0; JGit itself is provided by GitBucket.
  "org.eclipse.jgit"                % "org.eclipse.jgit.ssh.jsch"     % "6.10.1.202505221210-r" exclude ("org.eclipse.jgit", "org.eclipse.jgit") exclude ("org.slf4j", "slf4j-api"),
)

libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.19" % "test"

// The tests run the GitBucket release WAR with the assembled plugin jar (downloaded once into target/).
Test / fork := true
Test / javaOptions ++= Seq(
  s"-Dmirror.pluginJar=${assembly.value}",
  s"-Dmirror.gitbucketVersion=${gitbucketVersion.value}",
  s"-Dmirror.warDir=${target.value}"
)

assembly / assemblyMergeStrategy := {
  case "plugin.properties"                            => MergeStrategy.first
  case x =>
    val oldStrategy = (assembly / assemblyMergeStrategy).value
    oldStrategy(x)
}
