set windows-shell := ["powershell.exe", "-NoLogo", "-Command"]

projectName := "sjsls.jvm"

default:
  just --list

setupIde:
  ./mill mill.bsp.BSP/install

compile:
  ./mill {{projectName}}.compile

test:
  ./mill {{projectName}}.test

checkOpts:
  ./mill {{projectName}}.run --help

updates:
  ./mill mill.javalib.Dependency/showUpdates

# Serve a scala-cli project with this checkout, e.g. `just serve ~/code/viteless --port 3006 --styles-dir ~/code/viteless/styles`
serve dir *args:
  ./mill -w {{projectName}}.runBackground --build-tool scala-cli --project-dir {{dir}} {{args}}

publishLocal:
  ./mill __.publishLocal

setupMill:
  curl -L https://raw.githubusercontent.com/lefou/millw/0.4.11/millw > mill && chmod +x mill

format:
  ./mill mill.scalalib.scalafmt.ScalafmtModule/reformatAll __.sources

fix:
  ./mill __.fix
