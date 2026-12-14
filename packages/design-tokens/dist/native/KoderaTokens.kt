// GENERATED FILE — DO NOT EDIT. kodera-native-tokens/1
// Public source checksum (SHA-256)
// 3a11550f7cc3c73d364e2f263945d39d4bc4355adcd6edf0a8d12f5a0cb37eeb
// Source file: tokens.json

package io.kodera.tokens

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight as ComposeFontWeight
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.text.TextStyle as ComposeTextStyle
import androidx.compose.ui.text.font.FontFamily as ComposeFontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em

public object KoderaTokens {
    public data class Palette(
        public val page: Color,
        public val surface: Color,
        public val sunken: Color,
        public val muted: Color,
        public val muted2: Color,
        public val hairline: Color,
        public val border: Color,
        public val borderSoft: Color,
        public val borderStrong: Color,
        public val inverse: Color,
        public val inverse2: Color,
        public val railLine: Color,
        public val ink: Color,
        public val ink2: Color,
        public val ink3: Color,
        public val ink4: Color,
        public val onInverse: Color,
        public val onInverseDim: Color,
        public val action: Color,
        public val actionHover: Color,
        public val accentSoft: Color,
        public val accentInk: Color,
        public val okOnDark: Color,
        public val badOnDark: Color,
        public val ok: Color,
        public val okSoft: Color,
        public val okInk: Color,
        public val okBorder: Color,
        public val warn: Color,
        public val warnSoft: Color,
        public val warnInk: Color,
        public val bad: Color,
        public val badSoft: Color,
        public val badInk: Color,
        public val shadow1: Color,
        public val shadow2: Color,
        public val t1Bg: Color,
        public val t1Fg: Color,
        public val t2Bg: Color,
        public val t2Fg: Color,
        public val t3Bg: Color,
        public val t3Fg: Color,
        public val t4Bg: Color,
        public val t4Fg: Color,
        public val t5Bg: Color,
        public val t5Fg: Color,
        public val t6Bg: Color,
        public val t6Fg: Color,
        public val elevated: Color,
        public val scrim: Color,
        public val borderInput: Color,
        public val placeholder: Color,
        public val disabled: Color,
        public val onDisabled: Color,
        public val cursor1: Color,
        public val cursor1Soft: Color,
        public val cursor2: Color,
        public val cursor2Soft: Color,
        public val cursor3: Color,
        public val cursor3Soft: Color,
        public val cursor4: Color,
        public val cursor4Soft: Color,
        public val cursor5: Color,
        public val cursor5Soft: Color,
        public val cursor6: Color,
        public val cursor6Soft: Color,
        public val tag1Bg: Color,
        public val tag1Fg: Color,
        public val tag2Bg: Color,
        public val tag2Fg: Color,
        public val tag3Bg: Color,
        public val tag3Fg: Color,
        public val tag4Bg: Color,
        public val tag4Fg: Color,
        public val tag5Bg: Color,
        public val tag5Fg: Color,
        public val tag6Bg: Color,
        public val tag6Fg: Color,
    )
    public val light = Palette(
        page = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        surface = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        sunken = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        muted = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        muted2 = Color(red = 0.8627450980392157f, green = 0.9019607843137255f, blue = 0.9411764705882353f, alpha = 1.0f),
        hairline = Color(red = 0.9490196078431372f, green = 0.9647058823529412f, blue = 0.9803921568627451f, alpha = 1.0f),
        border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f),
        borderSoft = Color(red = 0.8941176470588236f, green = 0.9176470588235294f, blue = 0.9450980392156862f, alpha = 1.0f),
        borderStrong = Color(red = 0.788235294117647f, green = 0.8274509803921568f, blue = 0.8705882352941177f, alpha = 1.0f),
        inverse = Color(red = 0.06666666666666667f, green = 0.09411764705882353f, blue = 0.15294117647058825f, alpha = 1.0f),
        inverse2 = Color(red = 0.11372549019607843f, green = 0.1450980392156863f, blue = 0.20784313725490197f, alpha = 1.0f),
        railLine = Color(red = 0.22745098039215686f, green = 0.27058823529411763f, blue = 0.34901960784313724f, alpha = 1.0f),
        ink = Color(red = 0.11764705882352941f, green = 0.1607843137254902f, blue = 0.2f, alpha = 1.0f),
        ink2 = Color(red = 0.33725490196078434f, green = 0.3843137254901961f, blue = 0.43137254901960786f, alpha = 1.0f),
        ink3 = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        ink4 = Color(red = 0.48627450980392156f, green = 0.5333333333333333f, blue = 0.5803921568627451f, alpha = 1.0f),
        onInverse = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        onInverseDim = Color(red = 0.7058823529411765f, green = 0.7490196078431373f, blue = 0.8f, alpha = 1.0f),
        action = Color(red = 0.16862745098039217f, green = 0.29411764705882354f, blue = 0.8588235294117647f, alpha = 1.0f),
        actionHover = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        accentSoft = Color(red = 0.8941176470588236f, green = 0.9137254901960784f, blue = 0.984313725490196f, alpha = 1.0f),
        accentInk = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        okOnDark = Color(red = 0.6588235294117647f, green = 0.8980392156862745f, blue = 0.7686274509803922f, alpha = 1.0f),
        badOnDark = Color(red = 1.0f, green = 0.7686274509803922f, blue = 0.7294117647058823f, alpha = 1.0f),
        ok = Color(red = 0.1803921568627451f, green = 0.5450980392156862f, blue = 0.3411764705882353f, alpha = 1.0f),
        okSoft = Color(red = 0.8901960784313725f, green = 0.9529411764705882f, blue = 0.9176470588235294f, alpha = 1.0f),
        okInk = Color(red = 0.10588235294117647f, green = 0.4196078431372549f, blue = 0.23529411764705882f, alpha = 1.0f),
        okBorder = Color(red = 0.7803921568627451f, green = 0.8941176470588236f, blue = 0.8274509803921568f, alpha = 1.0f),
        warn = Color(red = 0.7176470588235294f, green = 0.4745098039215686f, blue = 0.12156862745098039f, alpha = 1.0f),
        warnSoft = Color(red = 0.984313725490196f, green = 0.9450980392156862f, blue = 0.8627450980392157f, alpha = 1.0f),
        warnInk = Color(red = 0.5411764705882353f, green = 0.35294117647058826f, blue = 0.06274509803921569f, alpha = 1.0f),
        bad = Color(red = 0.7607843137254902f, green = 0.21568627450980393f, blue = 0.16862745098039217f, alpha = 1.0f),
        badSoft = Color(red = 0.984313725490196f, green = 0.8980392156862745f, blue = 0.8862745098039215f, alpha = 1.0f),
        badInk = Color(red = 0.7098039215686275f, green = 0.19607843137254902f, blue = 0.12156862745098039f, alpha = 1.0f),
        shadow1 = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.25f),
        shadow2 = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.35f),
        t1Bg = Color(red = 0.8941176470588236f, green = 0.9137254901960784f, blue = 0.984313725490196f, alpha = 1.0f),
        t1Fg = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        t2Bg = Color(red = 0.8901960784313725f, green = 0.9529411764705882f, blue = 0.9176470588235294f, alpha = 1.0f),
        t2Fg = Color(red = 0.12156862745098039f, green = 0.47843137254901963f, blue = 0.27058823529411763f, alpha = 1.0f),
        t3Bg = Color(red = 0.984313725490196f, green = 0.9450980392156862f, blue = 0.8627450980392157f, alpha = 1.0f),
        t3Fg = Color(red = 0.5411764705882353f, green = 0.35294117647058826f, blue = 0.06274509803921569f, alpha = 1.0f),
        t4Bg = Color(red = 0.984313725490196f, green = 0.8980392156862745f, blue = 0.8862745098039215f, alpha = 1.0f),
        t4Fg = Color(red = 0.7098039215686275f, green = 0.19607843137254902f, blue = 0.12156862745098039f, alpha = 1.0f),
        t5Bg = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        t5Fg = Color(red = 0.33725490196078434f, green = 0.3843137254901961f, blue = 0.43137254901960786f, alpha = 1.0f),
        t6Bg = Color(red = 0.8627450980392157f, green = 0.9019607843137255f, blue = 0.9411764705882353f, alpha = 1.0f),
        t6Fg = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 1.0f),
        elevated = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        scrim = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.55f),
        borderInput = Color(red = 0.48627450980392156f, green = 0.5333333333333333f, blue = 0.5803921568627451f, alpha = 1.0f),
        placeholder = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        disabled = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        onDisabled = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        cursor1 = Color(red = 0.054901960784313725f, green = 0.3764705882352941f, blue = 0.6392156862745098f, alpha = 1.0f),
        cursor1Soft = Color(red = 0.8941176470588236f, green = 0.9411764705882353f, blue = 0.984313725490196f, alpha = 1.0f),
        cursor2 = Color(red = 0.38823529411764707f, green = 0.21176470588235294f, blue = 0.7607843137254902f, alpha = 1.0f),
        cursor2Soft = Color(red = 0.9372549019607843f, green = 0.9137254901960784f, blue = 0.9882352941176471f, alpha = 1.0f),
        cursor3 = Color(red = 0.054901960784313725f, green = 0.43137254901960786f, blue = 0.47058823529411764f, alpha = 1.0f),
        cursor3Soft = Color(red = 0.8901960784313725f, green = 0.9568627450980393f, blue = 0.9647058823529412f, alpha = 1.0f),
        cursor4 = Color(red = 0.6588235294117647f, green = 0.1411764705882353f, blue = 0.40784313725490196f, alpha = 1.0f),
        cursor4Soft = Color(red = 0.9803921568627451f, green = 0.9176470588235294f, blue = 0.9490196078431372f, alpha = 1.0f),
        cursor5 = Color(red = 0.6745098039215687f, green = 0.30196078431372547f, blue = 0.047058823529411764f, alpha = 1.0f),
        cursor5Soft = Color(red = 0.9921568627450981f, green = 0.9411764705882353f, blue = 0.8941176470588236f, alpha = 1.0f),
        cursor6 = Color(red = 0.06666666666666667f, green = 0.4588235294117647f, blue = 0.33725490196078434f, alpha = 1.0f),
        cursor6Soft = Color(red = 0.8941176470588236f, green = 0.9607843137254902f, blue = 0.9333333333333333f, alpha = 1.0f),
        tag1Bg = Color(red = 0.9450980392156862f, green = 0.9333333333333333f, blue = 0.9882352941176471f, alpha = 1.0f),
        tag1Fg = Color(red = 0.30196078431372547f, green = 0.17254901960784313f, blue = 0.6509803921568628f, alpha = 1.0f),
        tag2Bg = Color(red = 0.8980392156862745f, green = 0.9568627450980393f, blue = 0.9647058823529412f, alpha = 1.0f),
        tag2Fg = Color(red = 0.054901960784313725f, green = 0.3686274509803922f, blue = 0.41568627450980394f, alpha = 1.0f),
        tag3Bg = Color(red = 0.9764705882352941f, green = 0.9215686274509803f, blue = 0.9568627450980393f, alpha = 1.0f),
        tag3Fg = Color(red = 0.5411764705882353f, green = 0.1411764705882353f, blue = 0.396078431372549f, alpha = 1.0f),
        tag4Bg = Color(red = 0.9019607843137255f, green = 0.9450980392156862f, blue = 0.9803921568627451f, alpha = 1.0f),
        tag4Fg = Color(red = 0.07058823529411765f, green = 0.3176470588235294f, blue = 0.47843137254901963f, alpha = 1.0f),
        tag5Bg = Color(red = 0.9607843137254902f, green = 0.9254901960784314f, blue = 0.9764705882352941f, alpha = 1.0f),
        tag5Fg = Color(red = 0.43137254901960786f, green = 0.1568627450980392f, blue = 0.5372549019607843f, alpha = 1.0f),
        tag6Bg = Color(red = 0.9333333333333333f, green = 0.9529411764705882f, blue = 0.9019607843137255f, alpha = 1.0f),
        tag6Fg = Color(red = 0.24705882352941178f, green = 0.3411764705882353f, blue = 0.10588235294117647f, alpha = 1.0f),
    )
    public val dark = Palette(
        page = Color(red = 0.03137254901960784f, green = 0.03529411764705882f, blue = 0.0392156862745098f, alpha = 1.0f),
        surface = Color(red = 0.0784313725490196f, green = 0.08235294117647059f, blue = 0.08627450980392157f, alpha = 1.0f),
        sunken = Color(red = 0.058823529411764705f, green = 0.06274509803921569f, blue = 0.06666666666666667f, alpha = 1.0f),
        muted = Color(red = 0.11764705882352941f, green = 0.12549019607843137f, blue = 0.13725490196078433f, alpha = 1.0f),
        muted2 = Color(red = 0.15294117647058825f, green = 0.16470588235294117f, blue = 0.1803921568627451f, alpha = 1.0f),
        hairline = Color(red = 0.10588235294117647f, green = 0.11372549019607843f, blue = 0.12549019607843137f, alpha = 1.0f),
        border = Color(red = 0.1568627450980392f, green = 0.16862745098039217f, blue = 0.18823529411764706f, alpha = 1.0f),
        borderSoft = Color(red = 0.12156862745098039f, green = 0.12941176470588237f, blue = 0.1411764705882353f, alpha = 1.0f),
        borderStrong = Color(red = 0.22745098039215686f, green = 0.24313725490196078f, blue = 0.27058823529411763f, alpha = 1.0f),
        inverse = Color(red = 0.0196078431372549f, green = 0.023529411764705882f, blue = 0.027450980392156862f, alpha = 1.0f),
        inverse2 = Color(red = 0.08627450980392157f, green = 0.09411764705882353f, blue = 0.10588235294117647f, alpha = 1.0f),
        railLine = Color(red = 0.14901960784313725f, green = 0.1607843137254902f, blue = 0.1803921568627451f, alpha = 1.0f),
        ink = Color(red = 0.9686274509803922f, green = 0.9725490196078431f, blue = 0.9725490196078431f, alpha = 1.0f),
        ink2 = Color(red = 0.788235294117647f, green = 0.803921568627451f, blue = 0.8274509803921568f, alpha = 1.0f),
        ink3 = Color(red = 0.6196078431372549f, green = 0.6392156862745098f, blue = 0.6745098039215687f, alpha = 1.0f),
        ink4 = Color(red = 0.5411764705882353f, green = 0.5607843137254902f, blue = 0.596078431372549f, alpha = 1.0f),
        onInverse = Color(red = 0.9686274509803922f, green = 0.9725490196078431f, blue = 0.9725490196078431f, alpha = 1.0f),
        onInverseDim = Color(red = 0.6470588235294118f, green = 0.6666666666666666f, blue = 0.7019607843137254f, alpha = 1.0f),
        action = Color(red = 0.2627450980392157f, green = 0.3803921568627451f, blue = 0.9333333333333333f, alpha = 1.0f),
        actionHover = Color(red = 0.22745098039215686f, green = 0.34901960784313724f, blue = 0.9098039215686274f, alpha = 1.0f),
        accentSoft = Color(red = 0.09411764705882353f, green = 0.12549019607843137f, blue = 0.25882352941176473f, alpha = 1.0f),
        accentInk = Color(red = 0.7058823529411765f, green = 0.7607843137254902f, blue = 1.0f, alpha = 1.0f),
        okOnDark = Color(red = 0.4980392156862745f, green = 0.8196078431372549f, blue = 0.6392156862745098f, alpha = 1.0f),
        badOnDark = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        ok = Color(red = 0.20784313725490197f, green = 0.6627450980392157f, blue = 0.41568627450980394f, alpha = 1.0f),
        okSoft = Color(red = 0.07058823529411765f, green = 0.16470588235294117f, blue = 0.11372549019607843f, alpha = 1.0f),
        okInk = Color(red = 0.38823529411764707f, green = 0.807843137254902f, blue = 0.5764705882352941f, alpha = 1.0f),
        okBorder = Color(red = 0.12156862745098039f, green = 0.29411764705882354f, blue = 0.2f, alpha = 1.0f),
        warn = Color(red = 0.8470588235294118f, green = 0.6078431372549019f, blue = 0.23529411764705882f, alpha = 1.0f),
        warnSoft = Color(red = 0.17254901960784313f, green = 0.1411764705882353f, blue = 0.07450980392156863f, alpha = 1.0f),
        warnInk = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        bad = Color(red = 0.7607843137254902f, green = 0.21568627450980393f, blue = 0.16862745098039217f, alpha = 1.0f),
        badSoft = Color(red = 0.2f, green = 0.10196078431372549f, blue = 0.10196078431372549f, alpha = 1.0f),
        badInk = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        shadow1 = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.5f),
        shadow2 = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.62f),
        t1Bg = Color(red = 0.10980392156862745f, green = 0.1450980392156863f, blue = 0.25098039215686274f, alpha = 1.0f),
        t1Fg = Color(red = 0.6627450980392157f, green = 0.7333333333333333f, blue = 1.0f, alpha = 1.0f),
        t2Bg = Color(red = 0.07058823529411765f, green = 0.16470588235294117f, blue = 0.11372549019607843f, alpha = 1.0f),
        t2Fg = Color(red = 0.38823529411764707f, green = 0.807843137254902f, blue = 0.5764705882352941f, alpha = 1.0f),
        t3Bg = Color(red = 0.17254901960784313f, green = 0.1411764705882353f, blue = 0.07450980392156863f, alpha = 1.0f),
        t3Fg = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        t4Bg = Color(red = 0.2f, green = 0.10196078431372549f, blue = 0.10196078431372549f, alpha = 1.0f),
        t4Fg = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        t5Bg = Color(red = 0.12941176470588237f, green = 0.16470588235294117f, blue = 0.2f, alpha = 1.0f),
        t5Fg = Color(red = 0.7254901960784313f, green = 0.7764705882352941f, blue = 0.8313725490196079f, alpha = 1.0f),
        t6Bg = Color(red = 0.14901960784313725f, green = 0.18823529411764706f, blue = 0.22745098039215686f, alpha = 1.0f),
        t6Fg = Color(red = 0.9098039215686274f, green = 0.9372549019607843f, blue = 0.9647058823529412f, alpha = 1.0f),
        elevated = Color(red = 0.09803921568627451f, green = 0.10196078431372549f, blue = 0.10980392156862745f, alpha = 1.0f),
        scrim = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.6f),
        borderInput = Color(red = 0.4588235294117647f, green = 0.47843137254901963f, blue = 0.5098039215686274f, alpha = 1.0f),
        placeholder = Color(red = 0.5725490196078431f, green = 0.592156862745098f, blue = 0.6274509803921569f, alpha = 1.0f),
        disabled = Color(red = 0.15294117647058825f, green = 0.16470588235294117f, blue = 0.1803921568627451f, alpha = 1.0f),
        onDisabled = Color(red = 0.6196078431372549f, green = 0.6392156862745098f, blue = 0.6745098039215687f, alpha = 1.0f),
        cursor1 = Color(red = 0.08627450980392157f, green = 0.44313725490196076f, blue = 0.7294117647058823f, alpha = 1.0f),
        cursor1Soft = Color(red = 0.06666666666666667f, green = 0.1450980392156863f, blue = 0.21176470588235294f, alpha = 1.0f),
        cursor2 = Color(red = 0.48627450980392156f, green = 0.3215686274509804f, blue = 0.8627450980392157f, alpha = 1.0f),
        cursor2Soft = Color(red = 0.1411764705882353f, green = 0.10588235294117647f, blue = 0.24313725490196078f, alpha = 1.0f),
        cursor3 = Color(red = 0.0784313725490196f, green = 0.4745098039215686f, blue = 0.5176470588235295f, alpha = 1.0f),
        cursor3Soft = Color(red = 0.058823529411764705f, green = 0.14901960784313725f, blue = 0.17254901960784313f, alpha = 1.0f),
        cursor4 = Color(red = 0.7568627450980392f, green = 0.20784313725490197f, blue = 0.4823529411764706f, alpha = 1.0f),
        cursor4Soft = Color(red = 0.19607843137254902f, green = 0.09019607843137255f, blue = 0.1568627450980392f, alpha = 1.0f),
        cursor5 = Color(red = 0.6941176470588235f, green = 0.3254901960784314f, blue = 0.06274509803921569f, alpha = 1.0f),
        cursor5Soft = Color(red = 0.1803921568627451f, green = 0.11764705882352941f, blue = 0.07058823529411765f, alpha = 1.0f),
        cursor6 = Color(red = 0.08235294117647059f, green = 0.4823529411764706f, blue = 0.3568627450980392f, alpha = 1.0f),
        cursor6Soft = Color(red = 0.06666666666666667f, green = 0.1607843137254902f, blue = 0.13333333333333333f, alpha = 1.0f),
        tag1Bg = Color(red = 0.13725490196078433f, green = 0.10588235294117647f, blue = 0.23529411764705882f, alpha = 1.0f),
        tag1Fg = Color(red = 0.8352941176470589f, green = 0.7843137254901961f, blue = 0.9803921568627451f, alpha = 1.0f),
        tag2Bg = Color(red = 0.06274509803921569f, green = 0.1568627450980392f, blue = 0.1803921568627451f, alpha = 1.0f),
        tag2Fg = Color(red = 0.6235294117647059f, green = 0.8784313725490196f, blue = 0.9176470588235294f, alpha = 1.0f),
        tag3Bg = Color(red = 0.19215686274509805f, green = 0.09019607843137255f, blue = 0.1568627450980392f, alpha = 1.0f),
        tag3Fg = Color(red = 0.9411764705882353f, green = 0.7254901960784313f, blue = 0.8627450980392157f, alpha = 1.0f),
        tag4Bg = Color(red = 0.07058823529411765f, green = 0.14901960784313725f, blue = 0.2196078431372549f, alpha = 1.0f),
        tag4Fg = Color(red = 0.6588235294117647f, green = 0.8352941176470589f, blue = 0.9607843137254902f, alpha = 1.0f),
        tag5Bg = Color(red = 0.16862745098039217f, green = 0.09411764705882353f, blue = 0.21176470588235294f, alpha = 1.0f),
        tag5Fg = Color(red = 0.8941176470588236f, green = 0.7450980392156863f, blue = 0.9607843137254902f, alpha = 1.0f),
        tag6Bg = Color(red = 0.11764705882352941f, green = 0.1568627450980392f, blue = 0.0784313725490196f, alpha = 1.0f),
        tag6Fg = Color(red = 0.7803921568627451f, green = 0.8705882352941177f, blue = 0.6274509803921569f, alpha = 1.0f),
    )
    public val black = Palette(
        page = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 1.0f),
        surface = Color(red = 0.043137254901960784f, green = 0.047058823529411764f, blue = 0.054901960784313725f, alpha = 1.0f),
        sunken = Color(red = 0.023529411764705882f, green = 0.023529411764705882f, blue = 0.027450980392156862f, alpha = 1.0f),
        muted = Color(red = 0.08235294117647059f, green = 0.09019607843137255f, blue = 0.10196078431372549f, alpha = 1.0f),
        muted2 = Color(red = 0.10588235294117647f, green = 0.11764705882352941f, blue = 0.13333333333333333f, alpha = 1.0f),
        hairline = Color(red = 0.07058823529411765f, green = 0.07450980392156863f, blue = 0.08627450980392157f, alpha = 1.0f),
        border = Color(red = 0.1411764705882353f, green = 0.1568627450980392f, blue = 0.17647058823529413f, alpha = 1.0f),
        borderSoft = Color(red = 0.10588235294117647f, green = 0.11764705882352941f, blue = 0.13333333333333333f, alpha = 1.0f),
        borderStrong = Color(red = 0.20392156862745098f, green = 0.22745098039215686f, blue = 0.2549019607843137f, alpha = 1.0f),
        inverse = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 1.0f),
        inverse2 = Color(red = 0.08627450980392157f, green = 0.09803921568627451f, blue = 0.11372549019607843f, alpha = 1.0f),
        railLine = Color(red = 0.1803921568627451f, green = 0.20392156862745098f, blue = 0.23137254901960785f, alpha = 1.0f),
        ink = Color(red = 0.9450980392156862f, green = 0.9568627450980393f, blue = 0.9725490196078431f, alpha = 1.0f),
        ink2 = Color(red = 0.7647058823529411f, green = 0.803921568627451f, blue = 0.8470588235294118f, alpha = 1.0f),
        ink3 = Color(red = 0.6078431372549019f, green = 0.6549019607843137f, blue = 0.7058823529411765f, alpha = 1.0f),
        ink4 = Color(red = 0.48627450980392156f, green = 0.5294117647058824f, blue = 0.5803921568627451f, alpha = 1.0f),
        onInverse = Color(red = 0.9686274509803922f, green = 0.9803921568627451f, blue = 0.9882352941176471f, alpha = 1.0f),
        onInverseDim = Color(red = 0.6392156862745098f, green = 0.6862745098039216f, blue = 0.7372549019607844f, alpha = 1.0f),
        action = Color(red = 0.2627450980392157f, green = 0.3803921568627451f, blue = 0.9333333333333333f, alpha = 1.0f),
        actionHover = Color(red = 0.22745098039215686f, green = 0.34901960784313724f, blue = 0.9098039215686274f, alpha = 1.0f),
        accentSoft = Color(red = 0.0784313725490196f, green = 0.10196078431372549f, blue = 0.1803921568627451f, alpha = 1.0f),
        accentInk = Color(red = 0.6823529411764706f, green = 0.7450980392156863f, blue = 1.0f, alpha = 1.0f),
        okOnDark = Color(red = 0.4980392156862745f, green = 0.8196078431372549f, blue = 0.6392156862745098f, alpha = 1.0f),
        badOnDark = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        ok = Color(red = 0.1843137254901961f, green = 0.6196078431372549f, blue = 0.38823529411764707f, alpha = 1.0f),
        okSoft = Color(red = 0.043137254901960784f, green = 0.12156862745098039f, blue = 0.0784313725490196f, alpha = 1.0f),
        okInk = Color(red = 0.37254901960784315f, green = 0.796078431372549f, blue = 0.5647058823529412f, alpha = 1.0f),
        okBorder = Color(red = 0.09019607843137255f, green = 0.22745098039215686f, blue = 0.15294117647058825f, alpha = 1.0f),
        warn = Color(red = 0.7764705882352941f, green = 0.5411764705882353f, blue = 0.19607843137254902f, alpha = 1.0f),
        warnSoft = Color(red = 0.13333333333333333f, green = 0.10588235294117647f, blue = 0.054901960784313725f, alpha = 1.0f),
        warnInk = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        bad = Color(red = 0.7607843137254902f, green = 0.21568627450980393f, blue = 0.16862745098039217f, alpha = 1.0f),
        badSoft = Color(red = 0.1450980392156863f, green = 0.07058823529411765f, blue = 0.058823529411764705f, alpha = 1.0f),
        badInk = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        shadow1 = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.7f),
        shadow2 = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.82f),
        t1Bg = Color(red = 0.0784313725490196f, green = 0.10196078431372549f, blue = 0.1803921568627451f, alpha = 1.0f),
        t1Fg = Color(red = 0.6627450980392157f, green = 0.7333333333333333f, blue = 1.0f, alpha = 1.0f),
        t2Bg = Color(red = 0.043137254901960784f, green = 0.12156862745098039f, blue = 0.0784313725490196f, alpha = 1.0f),
        t2Fg = Color(red = 0.38823529411764707f, green = 0.807843137254902f, blue = 0.5764705882352941f, alpha = 1.0f),
        t3Bg = Color(red = 0.13333333333333333f, green = 0.10588235294117647f, blue = 0.054901960784313725f, alpha = 1.0f),
        t3Fg = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        t4Bg = Color(red = 0.1450980392156863f, green = 0.07058823529411765f, blue = 0.058823529411764705f, alpha = 1.0f),
        t4Fg = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        t5Bg = Color(red = 0.08627450980392157f, green = 0.09803921568627451f, blue = 0.11372549019607843f, alpha = 1.0f),
        t5Fg = Color(red = 0.7647058823529411f, green = 0.803921568627451f, blue = 0.8470588235294118f, alpha = 1.0f),
        t6Bg = Color(red = 0.10588235294117647f, green = 0.11764705882352941f, blue = 0.13333333333333333f, alpha = 1.0f),
        t6Fg = Color(red = 0.9450980392156862f, green = 0.9568627450980393f, blue = 0.9725490196078431f, alpha = 1.0f),
        elevated = Color(red = 0.0784313725490196f, green = 0.08627450980392157f, blue = 0.09803921568627451f, alpha = 1.0f),
        scrim = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.72f),
        borderInput = Color(red = 0.3764705882352941f, green = 0.41568627450980394f, blue = 0.4588235294117647f, alpha = 1.0f),
        placeholder = Color(red = 0.48627450980392156f, green = 0.5294117647058824f, blue = 0.5803921568627451f, alpha = 1.0f),
        disabled = Color(red = 0.10588235294117647f, green = 0.11764705882352941f, blue = 0.13333333333333333f, alpha = 1.0f),
        onDisabled = Color(red = 0.6078431372549019f, green = 0.6549019607843137f, blue = 0.7058823529411765f, alpha = 1.0f),
        cursor1 = Color(red = 0.09411764705882353f, green = 0.45098039215686275f, blue = 0.7372549019607844f, alpha = 1.0f),
        cursor1Soft = Color(red = 0.043137254901960784f, green = 0.10196078431372549f, blue = 0.1568627450980392f, alpha = 1.0f),
        cursor2 = Color(red = 0.5019607843137255f, green = 0.33725490196078434f, blue = 0.8784313725490196f, alpha = 1.0f),
        cursor2Soft = Color(red = 0.10588235294117647f, green = 0.07450980392156863f, blue = 0.18823529411764706f, alpha = 1.0f),
        cursor3 = Color(red = 0.08235294117647059f, green = 0.49019607843137253f, blue = 0.5333333333333333f, alpha = 1.0f),
        cursor3Soft = Color(red = 0.043137254901960784f, green = 0.11764705882352941f, blue = 0.13725490196078433f, alpha = 1.0f),
        cursor4 = Color(red = 0.7725490196078432f, green = 0.2196078431372549f, blue = 0.49411764705882355f, alpha = 1.0f),
        cursor4Soft = Color(red = 0.14901960784313725f, green = 0.06274509803921569f, blue = 0.11764705882352941f, alpha = 1.0f),
        cursor5 = Color(red = 0.7137254901960784f, green = 0.3333333333333333f, blue = 0.06666666666666667f, alpha = 1.0f),
        cursor5Soft = Color(red = 0.13725490196078433f, green = 0.08235294117647059f, blue = 0.043137254901960784f, alpha = 1.0f),
        cursor6 = Color(red = 0.09019607843137255f, green = 0.4980392156862745f, blue = 0.3686274509803922f, alpha = 1.0f),
        cursor6Soft = Color(red = 0.043137254901960784f, green = 0.12156862745098039f, blue = 0.09803921568627451f, alpha = 1.0f),
        tag1Bg = Color(red = 0.09803921568627451f, green = 0.07450980392156863f, blue = 0.17254901960784313f, alpha = 1.0f),
        tag1Fg = Color(red = 0.8745098039215686f, green = 0.8313725490196079f, blue = 0.9882352941176471f, alpha = 1.0f),
        tag2Bg = Color(red = 0.0392156862745098f, green = 0.11764705882352941f, blue = 0.13725490196078433f, alpha = 1.0f),
        tag2Fg = Color(red = 0.6901960784313725f, green = 0.9058823529411765f, blue = 0.9372549019607843f, alpha = 1.0f),
        tag3Bg = Color(red = 0.1450980392156863f, green = 0.06274509803921569f, blue = 0.11764705882352941f, alpha = 1.0f),
        tag3Fg = Color(red = 0.9607843137254902f, green = 0.7803921568627451f, blue = 0.8941176470588236f, alpha = 1.0f),
        tag4Bg = Color(red = 0.047058823529411764f, green = 0.10980392156862745f, blue = 0.16862745098039217f, alpha = 1.0f),
        tag4Fg = Color(red = 0.7215686274509804f, green = 0.8666666666666667f, blue = 0.9725490196078431f, alpha = 1.0f),
        tag5Bg = Color(red = 0.12549019607843137f, green = 0.06666666666666667f, blue = 0.1607843137254902f, alpha = 1.0f),
        tag5Fg = Color(red = 0.9215686274509803f, green = 0.796078431372549f, blue = 0.9725490196078431f, alpha = 1.0f),
        tag6Bg = Color(red = 0.08235294117647059f, green = 0.11372549019607843f, blue = 0.050980392156862744f, alpha = 1.0f),
        tag6Fg = Color(red = 0.8274509803921568f, green = 0.9019607843137255f, blue = 0.6980392156862745f, alpha = 1.0f),
    )
    public val ciel = Palette(
        page = Color(red = 0.9333333333333333f, green = 0.9607843137254902f, blue = 0.9882352941176471f, alpha = 1.0f),
        surface = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        sunken = Color(red = 0.9607843137254902f, green = 0.9764705882352941f, blue = 0.9921568627450981f, alpha = 1.0f),
        muted = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        muted2 = Color(red = 0.8627450980392157f, green = 0.9019607843137255f, blue = 0.9411764705882353f, alpha = 1.0f),
        hairline = Color(red = 0.9490196078431372f, green = 0.9647058823529412f, blue = 0.9803921568627451f, alpha = 1.0f),
        border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f),
        borderSoft = Color(red = 0.8941176470588236f, green = 0.9176470588235294f, blue = 0.9450980392156862f, alpha = 1.0f),
        borderStrong = Color(red = 0.788235294117647f, green = 0.8274509803921568f, blue = 0.8705882352941177f, alpha = 1.0f),
        inverse = Color(red = 0.06666666666666667f, green = 0.09411764705882353f, blue = 0.15294117647058825f, alpha = 1.0f),
        inverse2 = Color(red = 0.11372549019607843f, green = 0.1450980392156863f, blue = 0.20784313725490197f, alpha = 1.0f),
        railLine = Color(red = 0.22745098039215686f, green = 0.27058823529411763f, blue = 0.34901960784313724f, alpha = 1.0f),
        ink = Color(red = 0.11764705882352941f, green = 0.1607843137254902f, blue = 0.2f, alpha = 1.0f),
        ink2 = Color(red = 0.33725490196078434f, green = 0.3843137254901961f, blue = 0.43137254901960786f, alpha = 1.0f),
        ink3 = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        ink4 = Color(red = 0.48627450980392156f, green = 0.5333333333333333f, blue = 0.5803921568627451f, alpha = 1.0f),
        onInverse = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        onInverseDim = Color(red = 0.7058823529411765f, green = 0.7490196078431373f, blue = 0.8f, alpha = 1.0f),
        action = Color(red = 0.16862745098039217f, green = 0.29411764705882354f, blue = 0.8588235294117647f, alpha = 1.0f),
        actionHover = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        accentSoft = Color(red = 0.8941176470588236f, green = 0.9137254901960784f, blue = 0.984313725490196f, alpha = 1.0f),
        accentInk = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        okOnDark = Color(red = 0.6588235294117647f, green = 0.8980392156862745f, blue = 0.7686274509803922f, alpha = 1.0f),
        badOnDark = Color(red = 1.0f, green = 0.7686274509803922f, blue = 0.7294117647058823f, alpha = 1.0f),
        ok = Color(red = 0.1803921568627451f, green = 0.5450980392156862f, blue = 0.3411764705882353f, alpha = 1.0f),
        okSoft = Color(red = 0.8901960784313725f, green = 0.9529411764705882f, blue = 0.9176470588235294f, alpha = 1.0f),
        okInk = Color(red = 0.10588235294117647f, green = 0.4196078431372549f, blue = 0.23529411764705882f, alpha = 1.0f),
        okBorder = Color(red = 0.7803921568627451f, green = 0.8941176470588236f, blue = 0.8274509803921568f, alpha = 1.0f),
        warn = Color(red = 0.7176470588235294f, green = 0.4745098039215686f, blue = 0.12156862745098039f, alpha = 1.0f),
        warnSoft = Color(red = 0.984313725490196f, green = 0.9450980392156862f, blue = 0.8627450980392157f, alpha = 1.0f),
        warnInk = Color(red = 0.5411764705882353f, green = 0.35294117647058826f, blue = 0.06274509803921569f, alpha = 1.0f),
        bad = Color(red = 0.7607843137254902f, green = 0.21568627450980393f, blue = 0.16862745098039217f, alpha = 1.0f),
        badSoft = Color(red = 0.984313725490196f, green = 0.8980392156862745f, blue = 0.8862745098039215f, alpha = 1.0f),
        badInk = Color(red = 0.7098039215686275f, green = 0.19607843137254902f, blue = 0.12156862745098039f, alpha = 1.0f),
        shadow1 = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.22f),
        shadow2 = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.32f),
        t1Bg = Color(red = 0.8941176470588236f, green = 0.9137254901960784f, blue = 0.984313725490196f, alpha = 1.0f),
        t1Fg = Color(red = 0.13725490196078433f, green = 0.25098039215686274f, blue = 0.7686274509803922f, alpha = 1.0f),
        t2Bg = Color(red = 0.8901960784313725f, green = 0.9529411764705882f, blue = 0.9176470588235294f, alpha = 1.0f),
        t2Fg = Color(red = 0.12156862745098039f, green = 0.47843137254901963f, blue = 0.27058823529411763f, alpha = 1.0f),
        t3Bg = Color(red = 0.984313725490196f, green = 0.9450980392156862f, blue = 0.8627450980392157f, alpha = 1.0f),
        t3Fg = Color(red = 0.5411764705882353f, green = 0.35294117647058826f, blue = 0.06274509803921569f, alpha = 1.0f),
        t4Bg = Color(red = 0.984313725490196f, green = 0.8980392156862745f, blue = 0.8862745098039215f, alpha = 1.0f),
        t4Fg = Color(red = 0.7098039215686275f, green = 0.19607843137254902f, blue = 0.12156862745098039f, alpha = 1.0f),
        t5Bg = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        t5Fg = Color(red = 0.33725490196078434f, green = 0.3843137254901961f, blue = 0.43137254901960786f, alpha = 1.0f),
        t6Bg = Color(red = 0.8627450980392157f, green = 0.9019607843137255f, blue = 0.9411764705882353f, alpha = 1.0f),
        t6Fg = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 1.0f),
        elevated = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f),
        scrim = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.55f),
        borderInput = Color(red = 0.48627450980392156f, green = 0.5333333333333333f, blue = 0.5803921568627451f, alpha = 1.0f),
        placeholder = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        disabled = Color(red = 0.9333333333333333f, green = 0.9490196078431372f, blue = 0.9647058823529412f, alpha = 1.0f),
        onDisabled = Color(red = 0.3607843137254902f, green = 0.40784313725490196f, blue = 0.4549019607843137f, alpha = 1.0f),
        cursor1 = Color(red = 0.054901960784313725f, green = 0.3764705882352941f, blue = 0.6392156862745098f, alpha = 1.0f),
        cursor1Soft = Color(red = 0.8941176470588236f, green = 0.9411764705882353f, blue = 0.984313725490196f, alpha = 1.0f),
        cursor2 = Color(red = 0.38823529411764707f, green = 0.21176470588235294f, blue = 0.7607843137254902f, alpha = 1.0f),
        cursor2Soft = Color(red = 0.9372549019607843f, green = 0.9137254901960784f, blue = 0.9882352941176471f, alpha = 1.0f),
        cursor3 = Color(red = 0.054901960784313725f, green = 0.43137254901960786f, blue = 0.47058823529411764f, alpha = 1.0f),
        cursor3Soft = Color(red = 0.8901960784313725f, green = 0.9568627450980393f, blue = 0.9647058823529412f, alpha = 1.0f),
        cursor4 = Color(red = 0.6588235294117647f, green = 0.1411764705882353f, blue = 0.40784313725490196f, alpha = 1.0f),
        cursor4Soft = Color(red = 0.9803921568627451f, green = 0.9176470588235294f, blue = 0.9490196078431372f, alpha = 1.0f),
        cursor5 = Color(red = 0.6745098039215687f, green = 0.30196078431372547f, blue = 0.047058823529411764f, alpha = 1.0f),
        cursor5Soft = Color(red = 0.9921568627450981f, green = 0.9411764705882353f, blue = 0.8941176470588236f, alpha = 1.0f),
        cursor6 = Color(red = 0.06666666666666667f, green = 0.4588235294117647f, blue = 0.33725490196078434f, alpha = 1.0f),
        cursor6Soft = Color(red = 0.8941176470588236f, green = 0.9607843137254902f, blue = 0.9333333333333333f, alpha = 1.0f),
        tag1Bg = Color(red = 0.9450980392156862f, green = 0.9333333333333333f, blue = 0.9882352941176471f, alpha = 1.0f),
        tag1Fg = Color(red = 0.30196078431372547f, green = 0.17254901960784313f, blue = 0.6509803921568628f, alpha = 1.0f),
        tag2Bg = Color(red = 0.8980392156862745f, green = 0.9568627450980393f, blue = 0.9647058823529412f, alpha = 1.0f),
        tag2Fg = Color(red = 0.054901960784313725f, green = 0.3686274509803922f, blue = 0.41568627450980394f, alpha = 1.0f),
        tag3Bg = Color(red = 0.9764705882352941f, green = 0.9215686274509803f, blue = 0.9568627450980393f, alpha = 1.0f),
        tag3Fg = Color(red = 0.5411764705882353f, green = 0.1411764705882353f, blue = 0.396078431372549f, alpha = 1.0f),
        tag4Bg = Color(red = 0.9019607843137255f, green = 0.9450980392156862f, blue = 0.9803921568627451f, alpha = 1.0f),
        tag4Fg = Color(red = 0.07058823529411765f, green = 0.3176470588235294f, blue = 0.47843137254901963f, alpha = 1.0f),
        tag5Bg = Color(red = 0.9607843137254902f, green = 0.9254901960784314f, blue = 0.9764705882352941f, alpha = 1.0f),
        tag5Fg = Color(red = 0.43137254901960786f, green = 0.1568627450980392f, blue = 0.5372549019607843f, alpha = 1.0f),
        tag6Bg = Color(red = 0.9333333333333333f, green = 0.9529411764705882f, blue = 0.9019607843137255f, alpha = 1.0f),
        tag6Fg = Color(red = 0.24705882352941178f, green = 0.3411764705882353f, blue = 0.10588235294117647f, alpha = 1.0f),
    )
    public val cielNuit = Palette(
        page = Color(red = 0.054901960784313725f, green = 0.06666666666666667f, blue = 0.12549019607843137f, alpha = 1.0f),
        surface = Color(red = 0.0784313725490196f, green = 0.10196078431372549f, blue = 0.17647058823529413f, alpha = 1.0f),
        sunken = Color(red = 0.06274509803921569f, green = 0.08235294117647059f, blue = 0.1411764705882353f, alpha = 1.0f),
        muted = Color(red = 0.11372549019607843f, green = 0.1411764705882353f, blue = 0.22745098039215686f, alpha = 1.0f),
        muted2 = Color(red = 0.1411764705882353f, green = 0.17254901960784313f, blue = 0.2627450980392157f, alpha = 1.0f),
        hairline = Color(red = 0.09019607843137255f, green = 0.10980392156862745f, blue = 0.1803921568627451f, alpha = 1.0f),
        border = Color(red = 0.1411764705882353f, green = 0.17254901960784313f, blue = 0.25882352941176473f, alpha = 1.0f),
        borderSoft = Color(red = 0.11372549019607843f, green = 0.1411764705882353f, blue = 0.2196078431372549f, alpha = 1.0f),
        borderStrong = Color(red = 0.18823529411764706f, green = 0.23137254901960785f, blue = 0.34509803921568627f, alpha = 1.0f),
        inverse = Color(red = 0.027450980392156862f, green = 0.03529411764705882f, blue = 0.050980392156862744f, alpha = 1.0f),
        inverse2 = Color(red = 0.08627450980392157f, green = 0.10588235294117647f, blue = 0.14901960784313725f, alpha = 1.0f),
        railLine = Color(red = 0.16470588235294117f, green = 0.19607843137254902f, blue = 0.25882352941176473f, alpha = 1.0f),
        ink = Color(red = 0.9294117647058824f, green = 0.9450980392156862f, blue = 0.9686274509803922f, alpha = 1.0f),
        ink2 = Color(red = 0.7215686274509804f, green = 0.7607843137254902f, blue = 0.8196078431372549f, alpha = 1.0f),
        ink3 = Color(red = 0.592156862745098f, green = 0.6392156862745098f, blue = 0.7098039215686275f, alpha = 1.0f),
        ink4 = Color(red = 0.49019607843137253f, green = 0.5411764705882353f, blue = 0.615686274509804f, alpha = 1.0f),
        onInverse = Color(red = 0.9529411764705882f, green = 0.9686274509803922f, blue = 0.984313725490196f, alpha = 1.0f),
        onInverseDim = Color(red = 0.6313725490196078f, green = 0.6784313725490196f, blue = 0.7450980392156863f, alpha = 1.0f),
        action = Color(red = 0.2627450980392157f, green = 0.3803921568627451f, blue = 0.9333333333333333f, alpha = 1.0f),
        actionHover = Color(red = 0.22745098039215686f, green = 0.34901960784313724f, blue = 0.9098039215686274f, alpha = 1.0f),
        accentSoft = Color(red = 0.10196078431372549f, green = 0.13725490196078433f, blue = 0.3137254901960784f, alpha = 1.0f),
        accentInk = Color(red = 0.6823529411764706f, green = 0.7450980392156863f, blue = 1.0f, alpha = 1.0f),
        okOnDark = Color(red = 0.4980392156862745f, green = 0.8196078431372549f, blue = 0.6392156862745098f, alpha = 1.0f),
        badOnDark = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        ok = Color(red = 0.20784313725490197f, green = 0.6627450980392157f, blue = 0.41568627450980394f, alpha = 1.0f),
        okSoft = Color(red = 0.07058823529411765f, green = 0.16470588235294117f, blue = 0.11372549019607843f, alpha = 1.0f),
        okInk = Color(red = 0.38823529411764707f, green = 0.807843137254902f, blue = 0.5764705882352941f, alpha = 1.0f),
        okBorder = Color(red = 0.12156862745098039f, green = 0.29411764705882354f, blue = 0.2f, alpha = 1.0f),
        warn = Color(red = 0.8470588235294118f, green = 0.6078431372549019f, blue = 0.23529411764705882f, alpha = 1.0f),
        warnSoft = Color(red = 0.17254901960784313f, green = 0.1411764705882353f, blue = 0.07450980392156863f, alpha = 1.0f),
        warnInk = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        bad = Color(red = 0.7607843137254902f, green = 0.21568627450980393f, blue = 0.16862745098039217f, alpha = 1.0f),
        badSoft = Color(red = 0.2f, green = 0.10196078431372549f, blue = 0.10196078431372549f, alpha = 1.0f),
        badInk = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        shadow1 = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.5f),
        shadow2 = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.62f),
        t1Bg = Color(red = 0.10980392156862745f, green = 0.1450980392156863f, blue = 0.25098039215686274f, alpha = 1.0f),
        t1Fg = Color(red = 0.6627450980392157f, green = 0.7333333333333333f, blue = 1.0f, alpha = 1.0f),
        t2Bg = Color(red = 0.07058823529411765f, green = 0.16470588235294117f, blue = 0.11372549019607843f, alpha = 1.0f),
        t2Fg = Color(red = 0.38823529411764707f, green = 0.807843137254902f, blue = 0.5764705882352941f, alpha = 1.0f),
        t3Bg = Color(red = 0.17254901960784313f, green = 0.1411764705882353f, blue = 0.07450980392156863f, alpha = 1.0f),
        t3Fg = Color(red = 0.8941176470588236f, green = 0.6980392156862745f, blue = 0.396078431372549f, alpha = 1.0f),
        t4Bg = Color(red = 0.2f, green = 0.10196078431372549f, blue = 0.10196078431372549f, alpha = 1.0f),
        t4Fg = Color(red = 0.9450980392156862f, green = 0.5686274509803921f, blue = 0.5137254901960784f, alpha = 1.0f),
        t5Bg = Color(red = 0.12941176470588237f, green = 0.16470588235294117f, blue = 0.2f, alpha = 1.0f),
        t5Fg = Color(red = 0.7254901960784313f, green = 0.7764705882352941f, blue = 0.8313725490196079f, alpha = 1.0f),
        t6Bg = Color(red = 0.14901960784313725f, green = 0.18823529411764706f, blue = 0.22745098039215686f, alpha = 1.0f),
        t6Fg = Color(red = 0.9098039215686274f, green = 0.9372549019607843f, blue = 0.9647058823529412f, alpha = 1.0f),
        elevated = Color(red = 0.10588235294117647f, green = 0.12941176470588237f, blue = 0.2196078431372549f, alpha = 1.0f),
        scrim = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.6f),
        borderInput = Color(red = 0.43137254901960786f, green = 0.49019607843137253f, blue = 0.5803921568627451f, alpha = 1.0f),
        placeholder = Color(red = 0.5607843137254902f, green = 0.6078431372549019f, blue = 0.6823529411764706f, alpha = 1.0f),
        disabled = Color(red = 0.1411764705882353f, green = 0.17254901960784313f, blue = 0.2627450980392157f, alpha = 1.0f),
        onDisabled = Color(red = 0.592156862745098f, green = 0.6392156862745098f, blue = 0.7098039215686275f, alpha = 1.0f),
        cursor1 = Color(red = 0.08627450980392157f, green = 0.44313725490196076f, blue = 0.7294117647058823f, alpha = 1.0f),
        cursor1Soft = Color(red = 0.06666666666666667f, green = 0.1450980392156863f, blue = 0.21176470588235294f, alpha = 1.0f),
        cursor2 = Color(red = 0.48627450980392156f, green = 0.3215686274509804f, blue = 0.8627450980392157f, alpha = 1.0f),
        cursor2Soft = Color(red = 0.1411764705882353f, green = 0.10588235294117647f, blue = 0.24313725490196078f, alpha = 1.0f),
        cursor3 = Color(red = 0.0784313725490196f, green = 0.4745098039215686f, blue = 0.5176470588235295f, alpha = 1.0f),
        cursor3Soft = Color(red = 0.058823529411764705f, green = 0.14901960784313725f, blue = 0.17254901960784313f, alpha = 1.0f),
        cursor4 = Color(red = 0.7568627450980392f, green = 0.20784313725490197f, blue = 0.4823529411764706f, alpha = 1.0f),
        cursor4Soft = Color(red = 0.19607843137254902f, green = 0.09019607843137255f, blue = 0.1568627450980392f, alpha = 1.0f),
        cursor5 = Color(red = 0.6941176470588235f, green = 0.3254901960784314f, blue = 0.06274509803921569f, alpha = 1.0f),
        cursor5Soft = Color(red = 0.1803921568627451f, green = 0.11764705882352941f, blue = 0.07058823529411765f, alpha = 1.0f),
        cursor6 = Color(red = 0.08235294117647059f, green = 0.4823529411764706f, blue = 0.3568627450980392f, alpha = 1.0f),
        cursor6Soft = Color(red = 0.06666666666666667f, green = 0.1607843137254902f, blue = 0.13333333333333333f, alpha = 1.0f),
        tag1Bg = Color(red = 0.13725490196078433f, green = 0.10588235294117647f, blue = 0.23529411764705882f, alpha = 1.0f),
        tag1Fg = Color(red = 0.8352941176470589f, green = 0.7843137254901961f, blue = 0.9803921568627451f, alpha = 1.0f),
        tag2Bg = Color(red = 0.06274509803921569f, green = 0.1568627450980392f, blue = 0.1803921568627451f, alpha = 1.0f),
        tag2Fg = Color(red = 0.6235294117647059f, green = 0.8784313725490196f, blue = 0.9176470588235294f, alpha = 1.0f),
        tag3Bg = Color(red = 0.19215686274509805f, green = 0.09019607843137255f, blue = 0.1568627450980392f, alpha = 1.0f),
        tag3Fg = Color(red = 0.9411764705882353f, green = 0.7254901960784313f, blue = 0.8627450980392157f, alpha = 1.0f),
        tag4Bg = Color(red = 0.07058823529411765f, green = 0.14901960784313725f, blue = 0.2196078431372549f, alpha = 1.0f),
        tag4Fg = Color(red = 0.6588235294117647f, green = 0.8352941176470589f, blue = 0.9607843137254902f, alpha = 1.0f),
        tag5Bg = Color(red = 0.16862745098039217f, green = 0.09411764705882353f, blue = 0.21176470588235294f, alpha = 1.0f),
        tag5Fg = Color(red = 0.8941176470588236f, green = 0.7450980392156863f, blue = 0.9607843137254902f, alpha = 1.0f),
        tag6Bg = Color(red = 0.11764705882352941f, green = 0.1568627450980392f, blue = 0.0784313725490196f, alpha = 1.0f),
        tag6Fg = Color(red = 0.7803921568627451f, green = 0.8705882352941177f, blue = 0.6274509803921569f, alpha = 1.0f),
    )
    public enum class ThemeFamily(public val id: String) { Givre("givre"), Ciel("ciel") }
    public enum class ThemeMode(public val id: String) { Light("light"), Dark("dark"), Black("black") }
    public enum class Theme(public val id: String, public val family: ThemeFamily, public val mode: ThemeMode, public val isDark: Boolean, public val isDefault: Boolean) {
        Light("light", ThemeFamily.Givre, ThemeMode.Light, false, false),
        Dark("dark", ThemeFamily.Givre, ThemeMode.Dark, true, true),
        Black("black", ThemeFamily.Givre, ThemeMode.Black, true, false),
        Ciel("ciel", ThemeFamily.Ciel, ThemeMode.Light, false, false),
        CielNuit("ciel-nuit", ThemeFamily.Ciel, ThemeMode.Dark, true, false);
        public val palette: Palette
            get() = when (this) {
                Light -> KoderaTokens.light
                Dark -> KoderaTokens.dark
                Black -> KoderaTokens.black
                Ciel -> KoderaTokens.ciel
                CielNuit -> KoderaTokens.cielNuit
            }
        public val materials: Materials
            get() = when (this) {
                Light -> MaterialSet.light
                Dark -> MaterialSet.dark
                Black -> MaterialSet.black
                Ciel -> MaterialSet.ciel
                CielNuit -> MaterialSet.cielNuit
            }
    }
    public data class Material(public val tint: Color, public val alpha: Float, public val blur: androidx.compose.ui.unit.Dp, public val saturation: Float, public val border: Color, public val fallback: Color)
    public data class Materials(public val bar: Material, public val panel: Material, public val popover: Material, public val dialog: Material)
    public object MaterialSet {
        public val light = Materials(
            bar = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f), fallback = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
            panel = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f), fallback = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
            popover = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f), fallback = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
            dialog = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.8509803921568627f, green = 0.8823529411764706f, blue = 0.9176470588235294f, alpha = 1.0f), fallback = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
        )
        public val dark = Materials(
            bar = Material(tint = Color(red = 0.0784313725490196f, green = 0.08235294117647059f, blue = 0.08627450980392157f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1568627450980392f, green = 0.16862745098039217f, blue = 0.18823529411764706f, alpha = 1.0f), fallback = Color(red = 0.0784313725490196f, green = 0.08235294117647059f, blue = 0.08627450980392157f, alpha = 1.0f)),
            panel = Material(tint = Color(red = 0.0784313725490196f, green = 0.08235294117647059f, blue = 0.08627450980392157f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1568627450980392f, green = 0.16862745098039217f, blue = 0.18823529411764706f, alpha = 1.0f), fallback = Color(red = 0.0784313725490196f, green = 0.08235294117647059f, blue = 0.08627450980392157f, alpha = 1.0f)),
            popover = Material(tint = Color(red = 0.09803921568627451f, green = 0.10196078431372549f, blue = 0.10980392156862745f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1568627450980392f, green = 0.16862745098039217f, blue = 0.18823529411764706f, alpha = 1.0f), fallback = Color(red = 0.09803921568627451f, green = 0.10196078431372549f, blue = 0.10980392156862745f, alpha = 1.0f)),
            dialog = Material(tint = Color(red = 0.09803921568627451f, green = 0.10196078431372549f, blue = 0.10980392156862745f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1568627450980392f, green = 0.16862745098039217f, blue = 0.18823529411764706f, alpha = 1.0f), fallback = Color(red = 0.09803921568627451f, green = 0.10196078431372549f, blue = 0.10980392156862745f, alpha = 1.0f)),
        )
        public val black = Materials(
            bar = Material(tint = Color(red = 0.043137254901960784f, green = 0.047058823529411764f, blue = 0.054901960784313725f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1411764705882353f, green = 0.1568627450980392f, blue = 0.17647058823529413f, alpha = 1.0f), fallback = Color(red = 0.043137254901960784f, green = 0.047058823529411764f, blue = 0.054901960784313725f, alpha = 1.0f)),
            panel = Material(tint = Color(red = 0.043137254901960784f, green = 0.047058823529411764f, blue = 0.054901960784313725f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1411764705882353f, green = 0.1568627450980392f, blue = 0.17647058823529413f, alpha = 1.0f), fallback = Color(red = 0.043137254901960784f, green = 0.047058823529411764f, blue = 0.054901960784313725f, alpha = 1.0f)),
            popover = Material(tint = Color(red = 0.0784313725490196f, green = 0.08627450980392157f, blue = 0.09803921568627451f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1411764705882353f, green = 0.1568627450980392f, blue = 0.17647058823529413f, alpha = 1.0f), fallback = Color(red = 0.0784313725490196f, green = 0.08627450980392157f, blue = 0.09803921568627451f, alpha = 1.0f)),
            dialog = Material(tint = Color(red = 0.0784313725490196f, green = 0.08627450980392157f, blue = 0.09803921568627451f, alpha = 1.0f), alpha = 1.0f, blur = 0.dp, saturation = 1.0f, border = Color(red = 0.1411764705882353f, green = 0.1568627450980392f, blue = 0.17647058823529413f, alpha = 1.0f), fallback = Color(red = 0.0784313725490196f, green = 0.08627450980392157f, blue = 0.09803921568627451f, alpha = 1.0f)),
        )
        public val ciel = Materials(
            bar = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 0.92f, blur = 20.dp, saturation = 1.4f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.72f), fallback = Color(red = 0.996078431372549f, green = 0.996078431372549f, blue = 1.0f, alpha = 1.0f)),
            panel = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 0.94f, blur = 28.dp, saturation = 1.4f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.72f), fallback = Color(red = 0.996078431372549f, green = 0.996078431372549f, blue = 1.0f, alpha = 1.0f)),
            popover = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 0.95f, blur = 32.dp, saturation = 1.5f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.72f), fallback = Color(red = 0.996078431372549f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
            dialog = Material(tint = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 1.0f), alpha = 0.97f, blur = 40.dp, saturation = 1.5f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.72f), fallback = Color(red = 0.996078431372549f, green = 1.0f, blue = 1.0f, alpha = 1.0f)),
        )
        public val cielNuit = Materials(
            bar = Material(tint = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.18823529411764706f, alpha = 1.0f), alpha = 0.9f, blur = 20.dp, saturation = 1.4f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.14f), fallback = Color(red = 0.07058823529411765f, green = 0.09019607843137255f, blue = 0.1803921568627451f, alpha = 1.0f)),
            panel = Material(tint = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.18823529411764706f, alpha = 1.0f), alpha = 0.92f, blur = 28.dp, saturation = 1.4f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.14f), fallback = Color(red = 0.07058823529411765f, green = 0.09019607843137255f, blue = 0.1843137254901961f, alpha = 1.0f)),
            popover = Material(tint = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.18823529411764706f, alpha = 1.0f), alpha = 0.94f, blur = 32.dp, saturation = 1.5f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.14f), fallback = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.1843137254901961f, alpha = 1.0f)),
            dialog = Material(tint = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.18823529411764706f, alpha = 1.0f), alpha = 0.96f, blur = 40.dp, saturation = 1.5f, border = Color(red = 1.0f, green = 1.0f, blue = 1.0f, alpha = 0.14f), fallback = Color(red = 0.07058823529411765f, green = 0.09411764705882353f, blue = 0.1843137254901961f, alpha = 1.0f)),
        )
    }
    public data class Spring(public val stiffness: Float, public val damping: Float, public val mass: Float, public val dampingRatio: Float, public val response: Float, public val settlingMillis: Int)
    public object Motion {
        public val snappy = Spring(stiffness = 420.0f, damping = 34.0f, mass = 1.0f, dampingRatio = 0.8295f, response = 0.3066f, settlingMillis = 400)
        public val gentle = Spring(stiffness = 170.0f, damping = 26.0f, mass = 1.0f, dampingRatio = 0.9971f, response = 0.4819f, settlingMillis = 650)
        public val bouncy = Spring(stiffness = 300.0f, damping = 18.0f, mass = 1.0f, dampingRatio = 0.5196f, response = 0.3628f, settlingMillis = 700)
    }
    public data class Family(public val primary: String, public val fallbacks: List<String>)
    public object Space {
        public val s1 = 4.dp
        public val s2 = 8.dp
        public val s3 = 12.dp
        public val s4 = 16.dp
        public val s5 = 20.dp
        public val s6 = 24.dp
        public val s8 = 32.dp
        public val s10 = 40.dp
        public val s12 = 48.dp
        public val shellRailWidth = 76.dp
        public val shellRailItemWidth = 68.dp
        public val shellHeaderHeight = 56.dp
        public val shellSidebarWidth = 264.dp
        public val shellDocumentMaxWidth = 780.dp
        public val shellDocumentMinWidth = 360.dp
        public val shellDockWidth = 340.dp
        public val shellDockOffset = 24.dp
        public val controlSelectionRingWidth = 5.dp
    }
    public object Radius {
        public val sm = 6.dp
        public val md = 10.dp
        public val lg = 16.dp
        public val xl = 20.dp
        public val full = 999.dp
    }
    public object FontSize {
        public val xs = 12.sp
        public val sm = 13.sp
        public val md = 14.sp
        public val mdPlus = 15.sp
        public val lg = 16.sp
        public val xl = 20.sp
        public val s2xl = 24.sp
        public val s3xl = 30.sp
        public val s4xl = 40.sp
    }
    public object FontWeight {
        public val regular = ComposeFontWeight(400)
        public val medium = ComposeFontWeight(500)
        public val semibold = ComposeFontWeight(600)
        public val bold = ComposeFontWeight(700)
        public val extrabold = ComposeFontWeight(800)
    }
    public object FontFamily {
        public val sans = Family(primary = "Inter Variable", fallbacks = listOf("Inter", "system-ui", "-apple-system", "Segoe UI", "sans-serif"))
        public val mono = Family(primary = "IBM Plex Mono", fallbacks = listOf("ui-monospace", "SF Mono", "Menlo", "monospace"))
        public val display = Family(primary = "Inter Variable", fallbacks = listOf("Inter", "system-ui", "-apple-system", "Segoe UI", "sans-serif"))
    }
    public data class ShadowLayer(public val color: Color, public val offsetX: Dp, public val offsetY: Dp, public val blur: Dp, public val spread: Dp)
    public object Tracking {
        public val normal = (0.0f).em
        public val sectionLabel = (0.04f).em
        public val tight = (-0.045f).em
        public val snug = (-0.02f).em
    }
    public object LineHeight {
        public val tight = 1.1f.em
        public val snug = 1.25f.em
        public val body = 1.55f.em
        public val mobileTitle = 1.1333333333333333f.em
        public val mobileHeadline = 1.3125f.em
        public val mobileBody = 1.5f.em
        public val mobileCompact = 1.3333333333333333f.em
        public val mobileCallout = 1.3571428571428572f.em
        public val mobileFootnote = 1.3846153846153846f.em
        public val mobileCaption = 1.3333333333333333f.em
    }
    public object TextStyle {
        public val largeTitle = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.s3xl, fontWeight = FontWeight.semibold, lineHeight = LineHeight.mobileTitle, letterSpacing = Tracking.tight, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val title = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.xl, fontWeight = FontWeight.semibold, lineHeight = LineHeight.snug, letterSpacing = Tracking.snug, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val headline = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.lg, fontWeight = FontWeight.semibold, lineHeight = LineHeight.mobileHeadline, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val body = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.lg, fontWeight = FontWeight.regular, lineHeight = LineHeight.mobileBody, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val bodyCompact = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.mdPlus, fontWeight = FontWeight.regular, lineHeight = LineHeight.mobileCompact, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val author = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.mdPlus, fontWeight = FontWeight.semibold, lineHeight = LineHeight.mobileCompact, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val callout = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.md, fontWeight = FontWeight.medium, lineHeight = LineHeight.mobileCallout, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val footnote = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.sm, fontWeight = FontWeight.regular, lineHeight = LineHeight.mobileFootnote, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val caption = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.xs, fontWeight = FontWeight.medium, lineHeight = LineHeight.mobileCaption, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val sectionLabel = ComposeTextStyle(fontFamily = ComposeFontFamily.SansSerif, fontSize = FontSize.xs, fontWeight = FontWeight.semibold, lineHeight = LineHeight.mobileCaption, letterSpacing = Tracking.sectionLabel, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val mono = ComposeTextStyle(fontFamily = ComposeFontFamily.Monospace, fontSize = FontSize.sm, fontWeight = FontWeight.regular, lineHeight = LineHeight.mobileFootnote, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
        public val monoCaption = ComposeTextStyle(fontFamily = ComposeFontFamily.Monospace, fontSize = FontSize.xs, fontWeight = FontWeight.regular, lineHeight = LineHeight.mobileCaption, letterSpacing = Tracking.normal, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
    }
    public object Duration {
        public val fast = 120
        public val base = 200
        public val slow = 320
        public val intro = 2200
    }
    public object Easing {
        public val out = CubicBezierEasing(0.2f, 0.7f, 0.3f, 1.0f)
        public val curtain = CubicBezierEasing(0.32f, 0.72f, 0.0f, 1.0f)
    }
    public object Mobile {
        public object Avatar {
            public val xs = 20.dp
            public val sm = 24.dp
            public val md = 32.dp
            public val lg = 36.dp
            public val xl = 64.dp
        }
        public object Icon {
            public val sm = 16.dp
            public val md = 20.dp
            public val lg = 24.dp
            public val xl = 28.dp
        }
        public object Row {
            public val channel = 40.dp
            public val list = 52.dp
            public val member = 44.dp
            public val sectionHeader = 32.dp
        }
        public object Message {
            public val avatarColumn = 36.dp
            public val gutter = 12.dp
            public val cozyPadTop = 8.dp
            public val cozyPadBottom = 4.dp
            public val compactPadY = 2.dp
            public val groupWindow = 300000
        }
        public object Badge {
            public val dot = 8.dp
            public val minSize = 18.dp
            public val padX = 5.dp
        }
        public object Presence {
            public val dotSm = 10.dp
            public val dotLg = 14.dp
            public val ringWidth = 2.dp
        }
        public object Composer {
            public val minHeight = 40.dp
            public val maxLines = 6
            public val sendSize = 32.dp
            public val attachSize = 36.dp
        }
        public object HitTarget {
            public val ios = 44.dp
            public val android = 48.dp
            public val minimum = android
        }
        public object Border {
            public val hairline = Dp.Hairline
        }
    }
    public object ElevationSet {
        public object light {
            public val raised = listOf(ShadowLayer(color = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.25f), offsetX = 0.dp, offsetY = 8.dp, blur = 24.dp, spread = -16.dp))
            public val overlay = listOf(ShadowLayer(color = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.35f), offsetX = 0.dp, offsetY = 20.dp, blur = 50.dp, spread = -20.dp))
            public val drawer = listOf(ShadowLayer(color = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.35f), offsetX = 0.dp, offsetY = 0.dp, blur = 64.dp, spread = -8.dp))
            public val dialog = listOf(ShadowLayer(color = Color(red = 0.1843137254901961f, green = 0.22745098039215686f, blue = 0.27058823529411763f, alpha = 0.35f), offsetX = 0.dp, offsetY = 32.dp, blur = 80.dp, spread = -24.dp))
        }
        public object dark {
            public val raised = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.5f), offsetX = 0.dp, offsetY = 8.dp, blur = 24.dp, spread = -16.dp))
            public val overlay = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.62f), offsetX = 0.dp, offsetY = 20.dp, blur = 50.dp, spread = -20.dp))
            public val drawer = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.62f), offsetX = 0.dp, offsetY = 0.dp, blur = 64.dp, spread = -8.dp))
            public val dialog = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.62f), offsetX = 0.dp, offsetY = 32.dp, blur = 80.dp, spread = -24.dp))
        }
        public object black {
            public val raised = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.7f), offsetX = 0.dp, offsetY = 8.dp, blur = 24.dp, spread = -16.dp))
            public val overlay = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.82f), offsetX = 0.dp, offsetY = 20.dp, blur = 50.dp, spread = -20.dp))
            public val drawer = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.82f), offsetX = 0.dp, offsetY = 0.dp, blur = 64.dp, spread = -8.dp))
            public val dialog = listOf(ShadowLayer(color = Color(red = 0.0f, green = 0.0f, blue = 0.0f, alpha = 0.82f), offsetX = 0.dp, offsetY = 32.dp, blur = 80.dp, spread = -24.dp))
        }
        public object ciel {
            public val raised = listOf(ShadowLayer(color = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.22f), offsetX = 0.dp, offsetY = 8.dp, blur = 24.dp, spread = -16.dp))
            public val overlay = listOf(ShadowLayer(color = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.32f), offsetX = 0.dp, offsetY = 20.dp, blur = 50.dp, spread = -20.dp))
            public val drawer = listOf(ShadowLayer(color = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.32f), offsetX = 0.dp, offsetY = 0.dp, blur = 64.dp, spread = -8.dp))
            public val dialog = listOf(ShadowLayer(color = Color(red = 0.11764705882352941f, green = 0.25098039215686274f, blue = 0.40784313725490196f, alpha = 0.32f), offsetX = 0.dp, offsetY = 32.dp, blur = 80.dp, spread = -24.dp))
        }
        public object cielNuit {
            public val raised = listOf(ShadowLayer(color = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.5f), offsetX = 0.dp, offsetY = 8.dp, blur = 24.dp, spread = -16.dp))
            public val overlay = listOf(ShadowLayer(color = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.62f), offsetX = 0.dp, offsetY = 20.dp, blur = 50.dp, spread = -20.dp))
            public val drawer = listOf(ShadowLayer(color = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.62f), offsetX = 0.dp, offsetY = 0.dp, blur = 64.dp, spread = -8.dp))
            public val dialog = listOf(ShadowLayer(color = Color(red = 0.00784313725490196f, green = 0.01568627450980392f, blue = 0.06274509803921569f, alpha = 0.62f), offsetX = 0.dp, offsetY = 32.dp, blur = 80.dp, spread = -24.dp))
        }
    }
}
