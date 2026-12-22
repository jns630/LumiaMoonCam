@echo off
setlocal EnableExtensions EnableDelayedExpansion
title LumiaMoonCam - Upload to GitHub

:: ============================================================
:: LumiaMoonCam GitHub Upload Script (.cmd)
:: Place this file INSIDE your unzipped LumiaMoonCam folder
:: (the folder containing build.gradle.kts and .github\)
:: and double-click it to initialize and push to GitHub.
:: ============================================================

set "GIT_EMAIL=jawwadnoaman7@gmail.com"
set "DEFAULT_USER=jns630"
set "DEFAULT_REPO=LumiaMoonCam"
set "DEFAULT_VISIBILITY=public"

echo.
echo ============================================================
echo   LumiaMoonCam - GitHub Upload ^& APK Build Trigger
echo ============================================================
echo   Commit Email : %GIT_EMAIL%
echo   Folder       : %CD%
echo ============================================================
echo.

:: Verify we are inside the LumiaMoonCam project folder
if not exist "settings.gradle.kts" (
    echo [ERROR] settings.gradle.kts not found in the current folder!
    echo Please move upload_to_github.cmd inside the unzipped LumiaMoonCam folder
    echo and run it again.
    echo.
    pause
    exit /b 1
)

:: Check that Git is installed
where git >nul 2>&1
if errorlevel 1 (
    echo [ERROR] Git for Windows is not installed or not in PATH.
    echo Download it from: https://git-scm.com/download/win
    echo.
    pause
    exit /b 1
)

:: Prompt for GitHub username (defaults to jns630)
set "GH_USER=%DEFAULT_USER%"
set /p "INPUT_USER=Enter GitHub username [%DEFAULT_USER%]: "
if not "%INPUT_USER%"=="" set "GH_USER=%INPUT_USER%"

:: Prompt for repository name (defaults to LumiaMoonCam)
set "REPO_NAME=%DEFAULT_REPO%"
set /p "INPUT_REPO=Enter GitHub repository name [%DEFAULT_REPO%]: "
if not "%INPUT_REPO%"=="" set "REPO_NAME=%INPUT_REPO%"

:: Prompt for visibility (used only if GitHub CLI creates the repo)
set "VISIBILITY=%DEFAULT_VISIBILITY%"
set /p "INPUT_VIS=Repository visibility - public/private [%DEFAULT_VISIBILITY%]: "
if not "%INPUT_VIS%"=="" set "VISIBILITY=%INPUT_VIS%"

set "REMOTE_URL=https://github.com/%GH_USER%/%REPO_NAME%.git"
echo.
echo Target Repository : %REMOTE_URL%
echo Git Author        : %GH_USER% ^<%GIT_EMAIL%^>
echo.

:: Write a clean .gitignore if one doesn't already exist
if not exist ".gitignore" (
    echo Creating .gitignore...
    > ".gitignore" (
        echo *.iml
        echo .gradle/
        echo local.properties
        echo .idea/
        echo .DS_Store
        echo build/
        echo app/build/
        echo captures/
        echo .externalNativeBuild/
        echo .cxx/
        echo upload_to_github.cmd
    )
)

:: Initialize Git repository if needed
if not exist ".git" (
    echo Initializing Git repository...
    git init -b main
    if errorlevel 1 (
        git init
        git checkout -b main
    )
) else (
    echo Existing .git repository detected.
)

:: Configure local repo identity (does not overwrite your global Git config)
git config user.name "%GH_USER%"
git config user.email "%GIT_EMAIL%"

:: Stage and commit all project files
echo.
echo Staging files...
git add .

git diff --cached --quiet
if errorlevel 1 (
    echo Creating commit...
    git commit -m "Initial LumiaMoonCam Camera2 project with GitHub Actions APK build"
) else (
    echo No new staged changes to commit.
)

:: Ensure remote origin points to the chosen repository
git remote get-url origin >nul 2>&1
if errorlevel 1 (
    git remote add origin "%REMOTE_URL%"
) else (
    git remote set-url origin "%REMOTE_URL%"
)

:: If GitHub CLI (gh) is installed and authenticated, create the repo automatically
where gh >nul 2>&1
if not errorlevel 1 (
    gh auth status >nul 2>&1
    if not errorlevel 1 (
        echo.
        echo Checking if repository %GH_USER%/%REPO_NAME% exists on GitHub...
        gh repo view "%GH_USER%/%REPO_NAME%" >nul 2>&1
        if errorlevel 1 (
            echo Creating GitHub repository %GH_USER%/%REPO_NAME% ^(%VISIBILITY%^)...
            gh repo create "%GH_USER%/%REPO_NAME%" --%VISIBILITY% --source=. --remote=origin --push
            if errorlevel 1 (
                echo [WARNING] Could not auto-create/push via gh CLI. Falling back to git push...
                git push -u origin main
            ) else (
                goto :SUCCESS
            )
        ) else (
            echo Repository already exists. Pushing main branch...
            git push -u origin main
            if not errorlevel 1 goto :SUCCESS
        )
    )
)

:: Standard push fallback (when gh CLI is not installed/logged in)
echo.
echo ------------------------------------------------------------
echo Make sure the empty repository already exists on GitHub:
echo   https://github.com/new
echo   Name: %REPO_NAME%   ^(DO NOT add README/.gitignore^)
echo ------------------------------------------------------------
echo.
pause
echo.
echo Pushing to %REMOTE_URL% ...
git push -u origin main

if errorlevel 1 (
    echo.
    echo [ERROR] Push failed.
    echo Check that:
    echo   1^) The repository %GH_USER%/%REPO_NAME% exists at https://github.com/%GH_USER%/%REPO_NAME%
    echo   2^) You are signed in with Git Credential Manager or a Personal Access Token
    echo   3^) If the remote already has commits, run: git pull origin main --rebase
    echo.
    pause
    exit /b 1
)

:SUCCESS
echo.
echo ============================================================
echo   Upload Complete!
echo ============================================================
echo   Repository : https://github.com/%GH_USER%/%REPO_NAME%
echo   APK Build  : https://github.com/%GH_USER%/%REPO_NAME%/actions
echo.
echo   Wait ~2 minutes in the Actions tab, open the green workflow
echo   run, and download "LumiaMoonCam-debug-apk" ^(app-debug.apk^).
echo ============================================================
echo.
pause
exit /b 0
