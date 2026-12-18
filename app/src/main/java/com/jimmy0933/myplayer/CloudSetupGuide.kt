package com.jimmy0933.myplayer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Step-by-step guide for creating the Google Cloud OAuth client that Google
 * sign-in needs. The package name and this install's SHA-1 are filled in live
 * and can be copied, so they always match the installed APK.
 */
@Composable
fun CloudSetupGuideDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val packageName = context.packageName
    val sha1 = remember { AppLog.signingSha1(context) }
    var copied by remember { mutableStateOf("") }
    fun copy(label: String, value: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(label, value))
        copied = label
    }
    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "關閉", tint = Color.White) }
                    Text("Google 雲端設定教學", color = Color.White, fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 4.dp)) {
                    Body("Google 規定每個要讀寫雲端硬碟的 App，都要在 Google Cloud 登記一個「Android OAuth 用戶端」。" +
                        "這是免費的，只需做一次，約 10 分鐘。建議用電腦瀏覽器操作比較方便。")

                    Section("你要填的兩個值")
                    CopyRow("套件名稱", packageName) { copy("套件名稱", packageName) }
                    CopyRow("SHA-1 憑證指紋", sha1) { copy("SHA-1", sha1) }
                    if (copied.isNotEmpty()) {
                        Text("已複製「$copied」", color = UiColors.Mint,
                            style = MaterialTheme.typography.labelSmall)
                    }

                    Step(1, "開啟 Google Cloud Console",
                        "用你要備份的 Google 帳號登入。上方「選取專案」→ 可直接選你已有的專案（例如記帳 App 用的那個），或按「新增專案」，名稱隨意（例如 MyPlayer）。")
                    LinkButton("開啟 console.cloud.google.com") { open("https://console.cloud.google.com/") }

                    Step(2, "啟用 Google Drive API",
                        "左上選單 →「API 和服務」→「程式庫」→ 搜尋「Google Drive API」→ 點進去按「啟用」。")
                    LinkButton("直接開啟 Drive API 頁面") {
                        open("https://console.cloud.google.com/apis/library/drive.googleapis.com")
                    }

                    Step(3, "設定 OAuth 同意畫面（Google Auth Platform）",
                        "左上選單 →「API 和服務」→「OAuth 同意畫面」（新版叫「Google Auth Platform」）→「開始」。\n" +
                            "• 應用程式名稱：My Player\n" +
                            "• 使用者支援電子郵件：選你自己\n" +
                            "• 目標對象：選「外部」\n" +
                            "• 聯絡資訊：填你自己的 Email\n" +
                            "→ 同意條款 →「建立」。")
                    LinkButton("開啟 Google Auth Platform") {
                        open("https://console.cloud.google.com/auth/overview")
                    }

                    Step(4, "把自己加成測試使用者（很重要）",
                        "Google Auth Platform →「目標對象」→ 發布狀態維持「測試中」→ 下方「測試使用者」按「新增使用者」→ 填你要在手機上登入的 Gmail → 儲存。\n" +
                            "沒加的話，登入時會被擋下或直接被取消。若之後照第 8 步發布成正式版，就不用再加測試使用者。")
                    LinkButton("開啟「目標對象」") { open("https://console.cloud.google.com/auth/audience") }

                    Step(5, "加入 Drive 權限範圍",
                        "Google Auth Platform →「資料存取」→「新增或移除範圍」→ 搜尋 drive.file，勾選\n" +
                            ".../auth/drive.file（只能存取此 App 建立的檔案）→ 更新 → 儲存。")
                    LinkButton("開啟「資料存取」") { open("https://console.cloud.google.com/auth/scopes") }

                    Step(6, "建立 Android 用戶端",
                        "Google Auth Platform →「用戶端」→「建立用戶端」→ 應用程式類型選「Android」。\n" +
                            "• 名稱：My Player\n" +
                            "• 套件名稱：貼上上方的套件名稱\n" +
                            "• SHA-1 憑證指紋：貼上上方的 SHA-1\n" +
                            "→「建立」。不需要下載任何檔案，也不用填用戶端密鑰。")
                    LinkButton("開啟「用戶端」") { open("https://console.cloud.google.com/auth/clients") }

                    Step(7, "回到 My Player 登入",
                        "設定生效通常要 5 分鐘，偶爾要更久。之後到「雲端」分頁按「連結 Google」，選帳號 → 會看到「Google 尚未驗證這個應用程式」→ 按「繼續」→ 允許存取。\n" +
                            "要用多個帳號備份，到「設定 → 雲端帳號管理」按「新增 Google 帳號」。")

                    Step(8, "發布成正式版（建議）",
                        "確認登入與備份都正常後，先到 Google Auth Platform →「品牌」填：\n" +
                            "• 應用程式首頁：https://jimmy0933.github.io/my-player/\n" +
                            "• 隱私權政策連結：https://jimmy0933.github.io/my-player/privacy.html\n" +
                            "• 授權網域：jimmy0933.github.io（按「新增網域」）\n" +
                            "• 不要上傳標誌（上傳就要送審）→ 儲存。\n" +
                            "再到「目標對象」→ 發布狀態「測試中」下方按「發布應用程式」→ 確認。\n" +
                            "• 好處：任何 Google 帳號都能直接新增，不用再一個個加測試使用者；授權也不會每 7 天過期。\n" +
                            "• 本 App 只用 drive.file（只能存取 App 自己上傳的檔案），屬於 Google 的非敏感權限，一般不需要送審。\n" +
                            "• 登入時仍可能看到「Google 尚未驗證這個應用程式」，按「繼續」即可。\n" +
                            "• 已連結的帳號不受影響，App 不用重裝。")
                    LinkButton("開啟「目標對象」") { open("https://console.cloud.google.com/auth/audience") }

                    Section("還是不行？")
                    Body("• 出現錯誤代碼 10：套件名稱或 SHA-1 填錯，或用戶端還沒生效。\n" +
                        "• 一按就顯示「已取消」：多半是第 4 步沒把帳號加成測試使用者，或第 6 步還沒建立。\n" +
                        "• 測試中狀態的授權約 7 天會過期，屆時到「雲端帳號管理」按「重新連結」，或照第 8 步發布成正式版。\n" +
                        "• 仍失敗時，到設定按「複製除錯紀錄」貼給開發者。")
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun Section(text: String) {
    Text(text, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
        modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
}

@Composable
private fun Body(text: String) {
    Text(text, color = UiColors.Subtle, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Step(number: Int, title: String, text: String) {
    Row(Modifier.padding(top = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(24.dp).background(UiColors.Lavender, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center) {
            Text("$number", color = UiColors.Background, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        Spacer(Modifier.width(10.dp))
        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
    Body(text)
}

@Composable
private fun LinkButton(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 0.dp)) {
        Icon(Icons.Default.OpenInNew, null, tint = UiColors.Mint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = UiColors.Mint)
    }
}

@Composable
private fun CopyRow(label: String, value: String, onCopy: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .background(UiColors.Panel, RoundedCornerShape(10.dp))
        .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = UiColors.Subtle, style = MaterialTheme.typography.labelSmall)
            Text(value, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        }
        IconButton(onClick = onCopy) { Icon(Icons.Default.ContentCopy, "複製$label", tint = UiColors.Mint) }
    }
}
