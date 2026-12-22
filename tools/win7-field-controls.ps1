param(
    [Parameter(Mandatory = $true)]
    [string]$ReadyFile
)

# Pure ASCII, Windows PowerShell 2.0 compatible, -STA host for WinForms ComboBox/TextBox field tests.
# Writes {"hwnd":"0x...","pid":N} to ReadyFile and pumps WinForms messages until closed.

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$win32Src = @"
using System;
using System.Runtime.InteropServices;
public static class FieldWin32 {
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    public static extern IntPtr CreateWindowExW(uint exStyle, string cls, string name, uint style, int x, int y, int w, int h,
        IntPtr parent, IntPtr menu, IntPtr inst, IntPtr param);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    public static extern IntPtr SendMessageW(IntPtr hwnd, uint msg, IntPtr wParam, string lParam);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    public static extern IntPtr SendMessageW(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam);
}
"@
Add-Type -TypeDefinition $win32Src

$form = New-Object System.Windows.Forms.Form
$form.Text = "Minion P0B Win7 Field Controls"
$form.Width = 520
$form.Height = 320
$form.StartPosition = [System.Windows.Forms.FormStartPosition]::CenterScreen

$nativeCombo = [IntPtr]::Zero
$form.Add_HandleCreated({
    if ($nativeCombo -eq [IntPtr]::Zero) {
        # WS_CHILD(0x40000000) | WS_VISIBLE(0x10000000) | CBS_DROPDOWNLIST(0x0003) | WS_TABSTOP(0x00010000)
        $style = [uint32]0x50010003
        $h = [FieldWin32]::CreateWindowExW([uint32]0, "ComboBox", "", $style, 20, 170, 320, 240, $form.Handle, [IntPtr]::Zero, [IntPtr]::Zero, [IntPtr]::Zero)
        $script:nativeCombo = $h
        if ($h -ne [IntPtr]::Zero) {
            [void][FieldWin32]::SendMessageW($h, [uint32]0x0143, [IntPtr]::Zero, "ItemAlpha")
            [void][FieldWin32]::SendMessageW($h, [uint32]0x0143, [IntPtr]::Zero, "ItemBeta")
            [void][FieldWin32]::SendMessageW($h, [uint32]0x0143, [IntPtr]::Zero, "ItemGamma")
            [void][FieldWin32]::SendMessageW($h, [uint32]0x014E, [IntPtr]0, [IntPtr]::Zero)
        }
    }
})

$form = New-Object System.Windows.Forms.Form
$label = New-Object System.Windows.Forms.Label
$label.Text = "ComboBox (items: Beijing/Shanghai/Guangzhou via Unicode)"
$label.Left = 20
$label.Top = 15
$label.Width = 460
$form.Controls.Add($label)

$combo = New-Object System.Windows.Forms.ComboBox
$combo.Name = "fieldCombo"
$combo.Left = 20
$combo.Top = 40
$combo.Width = 320
$combo.DropDownStyle = [System.Windows.Forms.ComboBoxStyle]::DropDownList
[void]$combo.Items.Add(([string][char]0x5317 + [string][char]0x4EAC))
[void]$combo.Items.Add(([string][char]0x4E0A + [string][char]0x6D77))
[void]$combo.Items.Add(([string][char]0x5E7F + [string][char]0x5DDE))
$combo.SelectedIndex = 0
$form.Controls.Add($combo)

$text = New-Object System.Windows.Forms.TextBox
$text.Name = "fieldEdit"
$text.Left = 20
$text.Top = 85
$text.Width = 460
$form.Controls.Add($text)

$btn = New-Object System.Windows.Forms.Button
$btn.Name = "fieldBtn"
$btn.Text = "Apply"
$btn.Left = 20
$btn.Top = 125
$btn.Width = 120
$form.Controls.Add($btn)

$form.Add_Shown({
    $h = $form.Handle.ToInt64()
    $nh = 0
    if ($nativeCombo -ne [IntPtr]::Zero) { $nh = $nativeCombo.ToInt64() }
    $json = '{"hwnd":"0x' + $h.ToString("x") + '","nativeComboHwnd":"0x' + $nh.ToString("x") + '","pid":' + $PID + '}'
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($ReadyFile, $json, $utf8NoBom)
})

try {
    [System.Windows.Forms.Application]::Run($form)
} finally {
    $form.Dispose()
}
